package dev.replica.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.replica.accounting.AccountingApplication;
import dev.replica.gl.GlApplication;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deposit -> wire out (trade date) -> settlement -> Storno, booked through accounting-service's
 * REST API as an upstream order system would, checking both GL structures after every step.
 */
class EndToEndTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String WIRE = "ORD-2";
    private static final String ISIN = "US0378331005";
    private static final LocalDate DEPOSIT_DAY = LocalDate.now().minusDays(3);
    private static final LocalDate TRADE_DAY = LocalDate.now().minusDays(2);
    private static final LocalDate SETTLEMENT_DAY = LocalDate.now().minusDays(1);

    private static final String[] IFRS_ACCOUNTS =
            {"1000", "1010", "1020", "2000", "2010", "2020", "4000", "4010", "4020", "9000", "9010", "9020", "9030"};
    private static final String[] LGAAP_ACCOUNTS =
            {"A000", "A100", "A200", "L000", "L100", "P000", "P100", "P200", "O000", "O100", "O200", "O300"};
    private static final Map<String, String> IFRS_EMPTY = ifrs();
    private static final Map<String, String> IFRS_AFTER_DEPOSIT = ifrs(
            "1000", "10000.00", "1010", "10000.00", "2000", "10000.00", "2010", "10000.00");
    private static final Map<String, String> IFRS_TRADE_DATE = ifrs(
            "1000", "12015.00", "1010", "10000.00", "1020", "2015.00", "2000", "12000.00", "2010", "10000.00",
            "2020", "2000.00", "4000", "15.00", "4010", "15.00");
    private static final Map<String, String> IFRS_SETTLED = ifrs(
            "1000", "10015.00", "1010", "8000.00", "1020", "2015.00", "2000", "10000.00", "2010", "10000.00",
            "4000", "15.00", "4010", "15.00");
    private static final Map<String, String> LGAAP_AFTER_DEPOSIT = lgaap(
            "A000", "10000.00", "A100", "10000.00", "L000", "10000.00", "L100", "10000.00");
    private static final Map<String, String> LGAAP_EMPTY = lgaap();
    private static final Map<String, String> LGAAP_SETTLED = lgaap(
            "A000", "10015.00", "A100", "8000.00", "A200", "2015.00", "L000", "10000.00", "L100", "10000.00",
            "P000", "15.00", "P100", "15.00");
    private static final String WIRE_AMOUNTS = "{\"PRINCIPAL\": 2000.00, \"FEE\": 15.00}";

    private static EmbeddedPostgres pg;
    private static ConfigurableApplicationContext accounting;
    private static ConfigurableApplicationContext gl;

    @BeforeAll
    static void start() throws Exception {
        pg = EmbeddedPostgres.builder().start();
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            for (String db : new String[] {"accounting", "gl"}) {
                s.execute("CREATE DATABASE " + db);
            }
        }
        accounting = boot(AccountingApplication.class, AccountingApplication.CONFIG_NAME, "accounting", null);
        gl = boot(GlApplication.class, GlApplication.CONFIG_NAME, "gl", url(accounting));
    }

    @AfterAll
    static void stop() throws Exception {
        for (ConfigurableApplicationContext ctx : new ConfigurableApplicationContext[] {gl, accounting}) {
            if (ctx != null) {
                ctx.close();
            }
        }
        if (pg != null) {
            pg.close();
        }
    }

    @Test
    void depositWireOutSettleAndStorno() throws Exception {
        assertBooked(bookDirect("ORD-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 10000.00}", DEPOSIT_DAY));
        assertBooked(bookDirect(WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, TRADE_DAY));

        // Stage 1, trade date: IFRS books the overdraft, suspense and fee; Local GAAP waits for settlement.
        assertGl("IFRS_BS_PNL", null, IFRS_TRADE_DATE);
        assertGl("LGAAP_BS_PNL", null, LGAAP_AFTER_DEPOSIT);

        // Replaying a booking posts nothing and changes no balance.
        HttpResponse<String> replay = bookDirect(WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, TRADE_DAY);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        assertGl("IFRS_BS_PNL", null, IFRS_TRADE_DATE);
        // A "replay" asking for something else is not a replay.
        assertRejected(bookDirect(WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", "{\"PRINCIPAL\": 2001.00, \"FEE\": 15.00}", TRADE_DAY),
                "already booked with a different request");

        assertBooked(bookDirect(WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, SETTLEMENT_DAY));

        // Stage 2, settlement: both standards converge, each with its own account codes.
        assertGl("IFRS_BS_PNL", null, IFRS_SETTLED);
        assertGl("LGAAP_BS_PNL", null, LGAAP_SETTLED);

        // An order's journal never goes back in time.
        assertRejected(bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}", TRADE_DAY), "before " + SETTLEMENT_DAY);
        assertBooked(bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}"));

        // Stage 3, Storno across both PKOs: back to the state after the deposit.
        assertGl("IFRS_BS_PNL", null, IFRS_AFTER_DEPOSIT);
        assertGl("LGAAP_BS_PNL", null, LGAAP_AFTER_DEPOSIT);

        // A reversed order is closed: nothing booked now could ever be reversed. A repeated Storno is a no-op.
        assertRejected(bookDirect(WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS), "already reversed");
        HttpResponse<String> stornoAgain = bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}");
        assertThat(stornoAgain.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stornoAgain.body()).get("postedTxIdsByPko").isEmpty()).isTrue();

        // History: the immutable journal rebuilds the GL as it stood at the end of each day.
        assertGl("IFRS_BS_PNL", DEPOSIT_DAY.minusDays(1), IFRS_EMPTY);
        assertGl("IFRS_BS_PNL", DEPOSIT_DAY, IFRS_AFTER_DEPOSIT);
        assertGl("IFRS_BS_PNL", TRADE_DAY, IFRS_TRADE_DATE);
        assertGl("LGAAP_BS_PNL", TRADE_DAY, LGAAP_AFTER_DEPOSIT);
        assertGl("IFRS_BS_PNL", SETTLEMENT_DAY, IFRS_SETTLED);
        assertGl("LGAAP_BS_PNL", SETTLEMENT_DAY, LGAAP_SETTLED);
        assertGl("IFRS_BS_PNL", LocalDate.now(), IFRS_AFTER_DEPOSIT);

        // Drill-down: overdraft account -> the position behind it and the rule side it matched -> its journal lines.
        JsonNode overdraft = getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1020?asOf=" + TRADE_DAY);
        assertThat(overdraft.get("amount").decimalValue()).isEqualByComparingTo("2015.00");
        assertThat(overdraft.get("contributions")).hasSize(1);
        JsonNode cli = overdraft.get("contributions").get(0);
        assertThat(cli.get("posId").asString()).isEqualTo("POS_IFRS_CLI_B");
        assertThat(cli.get("ruleSide").asString()).isEqualTo("DEBIT");
        // The client account gets one total line per event; the components sit on the net position.
        List<JsonNode> cliLines = new ArrayList<>();
        getJson(url(accounting) + "/bookings?posId=POS_IFRS_CLI_B&asOf=" + TRADE_DAY).forEach(line -> {
            if (WIRE.equals(line.get("refId").asString())) {
                cliLines.add(line);
            }
        });
        assertThat(cliLines).hasSize(1);
        assertThat(cliLines.get(0).get("bookKind").asString()).isEqualTo("TOTAL");
        assertThat(cliLines.get(0).get("contractualDelta").decimalValue()).isEqualByComparingTo("2015.00");
        assertThat(cliLines.get(0).get("bookingDate").asString()).isEqualTo(TRADE_DAY.toString());
        // An owner account drills into every leaf below it.
        assertThat(getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1000?asOf=" + TRADE_DAY).get("contributions")).hasSize(2);
        // The whole order across both PKOs: 14 IFRS + 6 Local GAAP lines (primary, total, secondary),
        // each mirrored once by the Storno.
        JsonNode orderLines = getJson(url(accounting) + "/bookings?refId=" + WIRE);
        assertThat(orderLines).hasSize(40);
        long mirrors = 0;
        for (JsonNode line : orderLines) {
            if (!line.get("stornoOf").isNull()) {
                mirrors++;
            }
        }
        assertThat(mirrors).isEqualTo(20);
    }

    /**
     * Client C buys 100 units of a security for 10,000 USD: trade date (TEMP_BOOKED) then settlement (BOOKED).
     * Dated before the other scenario, so each as-of view below sees only this case.
     */
    @Test
    void securitiesBuyTradeDateThenSettlement() throws Exception {
        LocalDate deposit = LocalDate.now().minusDays(6);
        LocalDate tradeDate = LocalDate.now().minusDays(5);
        LocalDate settlementDate = LocalDate.now().minusDays(4);
        assertBooked(bookDirect("SEC-DEP", "DEPOSIT", "BOOKED", "ACC_CLIENT_C", "{\"PRINCIPAL\": 10000.00}", deposit));
        assertBooked(bookSecurities("SEC-1", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, tradeDate));

        // Trade date: IFRS (contractual) owes 10,000 to the market via suspense; Local GAAP waits for settlement.
        // Off balance (in quantities): the bank is owed 100 units at the custodian and owes them to the client.
        assertGl("IFRS_BS_PNL", tradeDate, ifrs(
                "1000", "10000.00", "1010", "10000.00", "2000", "10000.00", "2020", "10000.00",
                "9010", "100.00", "9020", "100.00"));
        assertGl("LGAAP_BS_PNL", tradeDate, LGAAP_AFTER_DEPOSIT);

        assertBooked(bookSecurities("SEC-1", "BOOKED", "DEP_CLIENT_C", ISIN, settlementDate));

        // Settlement: the cash has left the nostro; the securities are custody holdings, off the bank's balance sheet.
        assertGl("IFRS_BS_PNL", settlementDate, ifrs("9010", "100.00", "9020", "100.00"));
        assertGl("LGAAP_BS_PNL", settlementDate, lgaap("O100", "100.00", "O200", "100.00"));

        // Positions (debit-positive): the client is owed 100 units in custody, the bank holds them at the custodian.
        String clientDepot = "/DEP_CLIENT_C/" + ISIN;
        String custodian = "/DEP_CUSTODIAN/" + ISIN;
        Map<String, String> ifrsTrade = positions("IFRS_PKO", tradeDate);
        assertThat(ifrsTrade).containsEntry("IFRS_PKO" + clientDepot, "-100.00/0.00")
                .containsEntry("IFRS_PKO" + custodian, "100.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "0.00/-10000.00")
                .containsEntry("POS_IFRS_SUSP", "-10000.00/0.00");
        Map<String, String> ifrsSettled = positions("IFRS_PKO", settlementDate);
        assertThat(ifrsSettled).containsEntry("IFRS_PKO" + clientDepot, "-100.00/-100.00")
                .containsEntry("IFRS_PKO" + custodian, "100.00/100.00")
                .containsEntry("POS_IFRS_CLI_C", "0.00/0.00")
                .containsEntry("POS_IFRS_SUSP", "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", tradeDate)).containsEntry("LOCAL_GAAP_PKO" + clientDepot, "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", settlementDate)).containsEntry("LOCAL_GAAP_PKO" + clientDepot, "-100.00/-100.00")
                .containsEntry("LOCAL_GAAP_PKO" + custodian, "100.00/100.00")
                .containsEntry("POS_LGAAP_CLI_C", "0.00/0.00");

        // A securities leg needs a depot and a security, and never lands on a cash account.
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", null, ISIN, null), "depotId and assetId are required");
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "DEP_CLIENT_C", "USD", null), "is not in the security master");
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "ACC_CLIENT_C", ISIN, null), "is not a client depot");
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "DEP/CLIENT_C", ISIN, null), "is not a client depot");
        // Both legs are required: cash without securities (or the reverse) would give value away.
        assertRejected(post(url(accounting) + "/bookings", """
                {"refId": "SEC-2", "bizType": "SEC_BUY", "eventStatus": "TEMP_BOOKED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {"PRINCIPAL": 10000.00}, "depotId": "DEP_CLIENT_C", "assetId": "%s"}""".formatted(ISIN)),
                "requires book kind(s) [QUANTITY]");
        // Settlement must hit the depot and security of its trade date (checked on an order not yet settled).
        assertBooked(bookSecurities("SEC-4", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, deposit));
        assertRejected(bookSecurities("SEC-4", "BOOKED", "DEP_CLIENT_C", "XS0000000002", deposit), "must settle what its TEMP_BOOKED booked");
        assertBooked(post(url(accounting) + "/bookings", """
                {"refId": "SEC-4", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {}, "bookingDate": "%s"}""".formatted(deposit)));

        // Storno of a full buy, both PKOs, on one day before the case above: 20 lines, each mirrored once.
        LocalDate stornoDay = deposit;
        assertBooked(bookSecurities("SEC-3", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(bookSecurities("SEC-3", "BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(post(url(accounting) + "/bookings", """
                {"refId": "SEC-3", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {}, "bookingDate": "%s"}""".formatted(stornoDay)));
        assertThat(getJson(url(accounting) + "/bookings?refId=SEC-3")).hasSize(40);
        assertThat(positions("IFRS_PKO", stornoDay)).containsEntry("IFRS_PKO" + clientDepot, "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "-10000.00/-10000.00");
        assertThat(positions("LOCAL_GAAP_PKO", stornoDay)).containsEntry("LOCAL_GAAP_PKO" + custodian, "0.00/0.00");

        // Leave nothing behind for the other scenarios' live views (custody now shows off balance).
        assertBooked(bookDirect("SEC-1", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}", settlementDate));
        assertBooked(bookDirect("SEC-DEP", "DEPOSIT", "REVERSED", "ACC_CLIENT_C", "{}", settlementDate));
        assertGl("IFRS_BS_PNL", settlementDate, IFRS_EMPTY);
        assertGl("LGAAP_BS_PNL", settlementDate, LGAAP_EMPTY);
    }

    @Test
    void accountingRejectsBookingsThatWouldPostNothingOrTheWrongThing() throws Exception {
        // Each case must be rejected with nothing claimed: a later valid booking for the same ref still posts.
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{}"), "requires book kind(s) [PRINCIPAL]");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCPAL\": 1.00}"), "requires book kind(s) [PRINCIPAL]");
        assertRejected(bookDirect("V-1", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00, \"PRINCPAL\": 1.00}"), "PRINCPAL");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00, \"FEE\": 1.00}"), "FEE");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_FEE_INC", "{\"PRINCIPAL\": 1.00}"), "not a client account");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 100000000000000000.00}"), "below 1E17");
        assertRejected(bookDirect("V-1", "DEPOSIT", "TEMP_BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"), "No PKO routing");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_UNKNOWN", "{\"PRINCIPAL\": 1.00}"), "No position for account ACC_UNKNOWN");
        assertRejected(bookDirect("V-1", null, "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"), "required");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}", LocalDate.now().plusDays(1)), "must be between");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}", LocalDate.of(1999, 12, 31)), "must be between");
        assertRejected(bookDirect("V-1", "DEPOSIT", "REBOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"), "reserved for rebooks");
        assertThat(accountingRows("SELECT count(*) FROM booking_batch WHERE ref_id = 'V-1'")).isZero();
    }


    @Test
    void journalIsAppendOnly() throws Exception {
        try (Connection c = pg.getDatabase("postgres", "accounting").getConnection(); Statement s = c.createStatement()) {
            for (String sql : new String[] {"DELETE FROM booking_tx", "UPDATE booking_tx SET book_kind = book_kind", "TRUNCATE booking_tx CASCADE"}) {
                assertThatThrownBy(() -> s.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");
            }
        }
    }

    @Test
    void pkoCodesMustNameAKnownPko() throws Exception {
        try (Connection c = pg.getDatabase("postgres", "accounting").getConnection(); Statement s = c.createStatement()) {
            for (String sql : new String[] {
                    "INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES ('DEPOSIT', 'BOOKED', 'IFRS')",
                    "INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual)"
                            + " VALUES ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL', 'CLIENT_ACC', 'CR', TRUE, TRUE)",
                    "INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, dest_role)"
                            + " VALUES ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL', 'BANK_CASH')",
                    "INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES ('POS_X', 'ACC_X', 'IFRS', 'CLIENT_CASH')",
                    "INSERT INTO booking_batch (ref_id, pko_code, event_status) VALUES ('X-1', 'IFRS', 'BOOKED')"}) {
                assertThatThrownBy(() -> s.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("_pko_fk");
            }
        }
    }

    /**
     * Balance Engine on its own days (booked 10 days ago, reversed 9 days ago, so other scenarios never see it):
     * ledger containers of one position type on different leaves, custody securities off balance,
     * accounts presented by their own debit/credit side, and accounts closed rather than deleted.
     */
    @Test
    void balanceEngineSidesContainersAndOffBalance() throws Exception {
        LocalDate day = LocalDate.now().minusDays(10);
        assertBooked(bookDirect("G-DEP", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 20000.00}", day));
        String buyWithFee = "{\"PRINCIPAL\": 10000.00, \"FEE\": 25.00, \"QUANTITY\": 100}";
        assertBooked(bookSecurities("G-SEC", "TEMP_BOOKED", buyWithFee, day));
        assertBooked(bookSecurities("G-SEC", "BOOKED", buyWithFee, day));

        // Securities commission lands on its own ledger container (4020), apart from payment fees (4010).
        assertGl("IFRS_BS_PNL", day, ifrs(
                "1000", "20025.00", "1010", "10000.00", "1020", "10025.00", "2000", "20000.00", "2010", "20000.00",
                "4000", "25.00", "4020", "25.00", "9010", "100.00", "9020", "100.00"));
        assertGl("LGAAP_BS_PNL", day, lgaap(
                "A000", "20025.00", "A100", "10000.00", "A200", "10025.00", "L000", "20000.00", "L100", "20000.00",
                "P000", "25.00", "P200", "25.00", "O100", "100.00", "O200", "100.00"));
        JsonNode commission = getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/4020?asOf=" + day).get("contributions");
        assertThat(commission).hasSize(1);
        assertThat(commission.get(0).get("accountId").asString()).isEqualTo("ACC_FEE_SEC");
        assertThat(commission.get(0).get("posType").asString()).isEqualTo("FEE_INCOME");
        JsonNode custody = getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/9020?asOf=" + day).get("contributions");
        assertThat(custody).hasSize(1);
        assertThat(custody.get(0).get("asset").asString()).isEqualTo(ISIN);
        assertThat(custody.get(0).get("presentedAmount").decimalValue()).isEqualByComparingTo("100.00");

        // A debit-side (expense) account under a credit-side P&L owner: the owner shows income minus expense.
        glExec("INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES ('TEST_SIDES', 'sides', 'IFRS_PKO', 'CONTRACTUAL')",
                """
                INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category, cred_deb) VALUES
                    ('TEST_SIDES', 'A',   NULL, 'assets',      'OWNER', 'ASSET',       'D'),
                    ('TEST_SIDES', 'A1',  'A',  'overdrafts',  'LEAF',  'ASSET',       'D'),
                    ('TEST_SIDES', 'L',   NULL, 'liabilities', 'OWNER', 'LIABILITY',   'C'),
                    ('TEST_SIDES', 'L1',  'L',  'deposits',    'LEAF',  'LIABILITY',   'C'),
                    ('TEST_SIDES', 'P',   NULL, 'p and l',     'OWNER', 'PNL',         'C'),
                    ('TEST_SIDES', 'INC', 'P',  'income',      'LEAF',  'PNL',         'C'),
                    ('TEST_SIDES', 'EXP', 'P',  'expense',     'LEAF',  'PNL',         'D'),
                    ('TEST_SIDES', 'O',   NULL, 'off balance', 'OWNER', 'OFF_BALANCE', 'D'),
                    ('TEST_SIDES', 'O1',  'O',  'custody',     'LEAF',  'OFF_BALANCE', 'D')""",
                """
                INSERT INTO balstru_rule (balstru_id, pos_type, balance_side, target_balacc_id) VALUES
                    ('TEST_SIDES', 'CLIENT_CASH',         'DEBIT',  'A1'),
                    ('TEST_SIDES', 'CLIENT_CASH',         'CREDIT', 'L1'),
                    ('TEST_SIDES', 'SETTLEMENT_SUSPENSE', 'ANY',    'L1'),
                    ('TEST_SIDES', 'FEE_INCOME',          'ANY',    'INC'),
                    ('TEST_SIDES', 'BANK_CASH',           'ANY',    'EXP'),
                    ('TEST_SIDES', 'CLIENT_SECURITIES',   'ANY',    'O1'),
                    ('TEST_SIDES', 'CUSTODY_SECURITIES',  'ANY',    'O1')""");
        JsonNode sides = getJson(url(gl) + "/gl/TEST_SIDES?asOf=" + day);
        Map<String, String> amounts = new TreeMap<>();
        for (JsonNode account : sides.get("accounts")) {
            amounts.put(account.get("balaccId").asString(), plain(account.get("amount")));
        }
        assertThat(amounts).containsEntry("EXP", "10000.00").containsEntry("INC", "25.00").containsEntry("P", "-9975.00")
                .containsEntry("O", "0.00");
        assertThat(sides.get("balanced").asBoolean()).isTrue();

        // A used account is closed, not deleted; positions it held then show up as unmapped.
        try (Connection c = pg.getDatabase("postgres", "gl").getConnection(); Statement s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("DELETE FROM balacc WHERE balstru_id = 'TEST_SIDES' AND balacc_id = 'INC'"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("closed, not deleted");
            assertThatThrownBy(() -> s.execute("TRUNCATE balacc CASCADE"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("closed, not deleted");
        }
        // Off-balance accounts never sit under a balance-sheet owner: that would put quantities into money totals.
        glExec("INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES ('TEST_MIX', 'mixed', 'IFRS_PKO', 'CONTRACTUAL')",
                "INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category, cred_deb) VALUES"
                        + " ('TEST_MIX', 'A', NULL, 'assets', 'OWNER', 'ASSET', 'D'), ('TEST_MIX', 'A9', 'A', 'custody', 'LEAF', 'OFF_BALANCE', 'D')");
        HttpResponse<String> mixed = get(url(gl) + "/gl/TEST_MIX?asOf=" + day);
        assertThat(mixed.statusCode()).isEqualTo(500);
        assertThat(mixed.body()).contains("mixes off-balance and balance-sheet accounts");
        glExec("UPDATE balacc SET closed = TRUE WHERE balstru_id = 'TEST_SIDES' AND balacc_id = 'INC'");
        JsonNode afterClose = getJson(url(gl) + "/gl/TEST_SIDES?asOf=" + day);
        assertThat(afterClose.get("balanced").asBoolean()).isFalse();
        assertThat(afterClose.get("unmappedPositions").toString()).contains("POS_IFRS_FEE_SEC");

        // Leave nothing behind for the other scenarios' live views.
        LocalDate next = day.plusDays(1);
        assertBooked(bookDirect("G-SEC", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}", next));
        assertBooked(bookDirect("G-DEP", "DEPOSIT", "REVERSED", "ACC_CLIENT_A", "{}", next));
        assertGl("IFRS_BS_PNL", next, IFRS_EMPTY);
    }

    /** Rebook (12 and 11 days ago): a changed secondary rule applies to an order already booked. */
    @Test
    void rebookAppliesTodaysRulesAndKeepsTheOldLinesMirrored() throws Exception {
        LocalDate day = LocalDate.now().minusDays(12);
        String amounts = "{\"PRINCIPAL\": 300.00, \"FEE\": 7.00}";
        assertBooked(bookDirect("R-1", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", amounts, day));
        assertThat(positions("IFRS_PKO", day)).containsEntry("POS_IFRS_FEE", "-7.00/0.00");

        String setDest = "UPDATE booking_rule SET dest_role = '%s' WHERE pko_code = 'IFRS_PKO' AND biz_type = 'WIRE_OUT'"
                + " AND event_status = 'TEMP_BOOKED' AND book_kind = 'FEE'";
        accountingExec(setDest.formatted("SEC_FEE_INCOME"));
        HttpResponse<String> rebooked;
        try {
            rebooked = post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, "");
        } finally {
            accountingExec(setDest.formatted("FEE_INCOME"));
        }
        assertBooked(rebooked);
        assertThat(JSON.readTree(rebooked.body()).get("eventStatus").asString()).isEqualTo("REBOOKED");
        // The fee moved to the destination in force at rebook time; the client's total is unchanged.
        assertThat(positions("IFRS_PKO", day)).containsEntry("POS_IFRS_FEE", "0.00/0.00")
                .containsEntry("POS_IFRS_FEE_SEC", "-7.00/0.00")
                .containsEntry("POS_IFRS_CLI_B", "307.00/0.00")
                .containsEntry("POS_IFRS_NET", "0.00/0.00");
        // Generation 0 (6 lines) is mirrored under REBOOKED; generation 1 books the event again (6 lines).
        JsonNode lines = getJson(url(accounting) + "/bookings?refId=R-1");
        assertThat(lines).hasSize(18);
        long regenerated = 0;
        long mirrored = 0;
        for (JsonNode line : lines) {
            regenerated += line.get("generation").asInt() == 1 ? 1 : 0;
            mirrored += "REBOOKED".equals(line.get("eventStatus").asString()) ? 1 : 0;
        }
        assertThat(regenerated).isEqualTo(6);
        assertThat(mirrored).isEqualTo(6);

        // A misconfigured secondary rule fails the whole rebook and leaves generation 1 as it was.
        String feeRule = " WHERE pko_code = 'IFRS_PKO' AND biz_type = 'WIRE_OUT' AND event_status = 'TEMP_BOOKED' AND book_kind = '%s'";
        try {
            accountingExec("UPDATE booking_rule SET dest_role = 'NET_POSITION'" + feeRule.formatted("FEE"));
            assertRejected(post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, ""), "cannot be a secondary destination");
            accountingExec("UPDATE booking_rule SET dest_role = 'FEE_INCOME', book_kind = 'FEE_X'" + feeRule.formatted("FEE"));
            assertRejected(post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, ""), "No secondary booking rule for book kind FEE");
        } finally {
            accountingExec("UPDATE booking_rule SET dest_role = 'FEE_INCOME', book_kind = 'FEE'"
                    + " WHERE pko_code = 'IFRS_PKO' AND biz_type = 'WIRE_OUT' AND event_status = 'TEMP_BOOKED' AND book_kind IN ('FEE', 'FEE_X')");
        }
        assertThat(getJson(url(accounting) + "/bookings?refId=R-1")).hasSize(18);

        // A replay of the rebooked event is still a no-op; the next event books into the new generation.
        HttpResponse<String> replay = bookDirect("R-1", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", amounts, day);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        LocalDate next = day.plusDays(1);
        assertBooked(bookDirect("R-1", "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", amounts, next));
        assertBooked(bookDirect("R-1", "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}", next));
        assertThat(positions("IFRS_PKO", next)).containsEntry("POS_IFRS_FEE_SEC", "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_B", "0.00/0.00");

        assertRejected(post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + next, ""), "already reversed");
        assertRejected(post(url(accounting) + "/bookings/R-NONE/rebook", ""), "Nothing to rebook");
    }

    /**
     * Instrument types on their own days (booked 16 days ago, all reversed 15 days ago): a bond with accrued
     * interest, fund units to 4 decimals, a sell, a future with variation margin, and an option bought and exercised.
     */
    @Test
    void instrumentTypesBondFundSellFuturesOptions() throws Exception {
        LocalDate day = LocalDate.now().minusDays(16);
        String bond = "XS0000000002";
        String fund = "LU0000000003";
        String future = "FUT_IDX_2703";
        String option = "OPT_IDX_2703_C100";
        assertBooked(bookDirect("I-DEP", "DEPOSIT", "BOOKED", "ACC_CLIENT_C", "{\"PRINCIPAL\": 100000.00}", day));
        String bondBuy = "{\"PRINCIPAL\": 9850.00, \"ACCRUED_INTEREST\": 120.00, \"QUANTITY\": 10000}";
        assertBooked(bookInstrument("I-BOND", "SEC_BUY", "TEMP_BOOKED", bondBuy, bond, day));
        assertBooked(bookInstrument("I-BOND", "SEC_BUY", "BOOKED", bondBuy, bond, day));
        String fundBuy = "{\"PRINCIPAL\": 1234.56, \"QUANTITY\": 12.3456}";
        assertBooked(bookInstrument("I-FUND-B", "SEC_BUY", "TEMP_BOOKED", fundBuy, fund, day));
        assertBooked(bookInstrument("I-FUND-B", "SEC_BUY", "BOOKED", fundBuy, fund, day));
        String fundSell = "{\"PRINCIPAL\": 230.00, \"FEE\": 1.50, \"QUANTITY\": 2.3}";
        assertBooked(bookInstrument("I-FUND-S", "SEC_SELL", "TEMP_BOOKED", fundSell, fund, day));
        assertBooked(bookInstrument("I-FUND-S", "SEC_SELL", "BOOKED", fundSell, fund, day));
        assertBooked(bookInstrument("I-FUT", "FUT_BUY", "BOOKED", "{\"QUANTITY\": 3, \"FEE\": 6.00}", future, day));
        assertBooked(bookInstrument("I-VM-1", "VAR_MARGIN_IN", "BOOKED", "{\"VARIATION_MARGIN\": 1500.00}", future, day));
        assertBooked(bookInstrument("I-VM-2", "VAR_MARGIN_OUT", "BOOKED", "{\"VARIATION_MARGIN\": 400.00}", future, day));
        assertBooked(bookInstrument("I-OPT-B", "OPT_BUY", "BOOKED", "{\"QUANTITY\": 2, \"PREMIUM\": 800.00}", option, day));
        assertBooked(bookInstrument("I-OPT-X", "OPT_EXERCISE", "BOOKED", "{\"QUANTITY\": 1, \"PRINCIPAL\": 300.00}", option, day));

        // Client cash: -100000 + 9970 + 1234.56 - 228.50 + 6 - 1500 + 400 + 800 - 300, on both bases once settled.
        String depot = "/DEP_CLIENT_C/";
        for (String pko : new String[] {"IFRS_PKO", "LOCAL_GAAP_PKO"}) {
            assertThat(positions(pko, day))
                    .containsEntry(pko + depot + bond, "-10000.00/-10000.00")
                    .containsEntry(pko + depot + fund, "-10.0456/-10.0456")
                    .containsEntry(pko + "/DEP_CUSTODIAN/" + fund, "10.0456/10.0456")
                    .containsEntry(pko + depot + future, "-3.00/-3.00")
                    .containsEntry(pko + "/DEP_CCP/" + future, "3.00/3.00")
                    .containsEntry(pko + depot + option, "-1.00/-1.00")
                    .containsEntry(pko + "/DEP_CCP/" + option, "1.00/1.00");
        }
        assertThat(positions("IFRS_PKO", day)).containsEntry("POS_IFRS_CLI_C", "-89617.94/-89617.94")
                .containsEntry("POS_IFRS_SUSP", "0.00/0.00")
                .containsEntry("POS_IFRS_NET", "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", day)).containsEntry("POS_LGAAP_CLI_C", "-89617.94/-89617.94");
        // Off balance: bank custody (bond + fund) and clearing-house contracts against everything the client holds.
        for (String[] chart : new String[][] {{"IFRS_BS_PNL", "9010", "9020", "9030"}, {"LGAAP_BS_PNL", "O100", "O200", "O300"}}) {
            JsonNode report = getJson(url(gl) + "/gl/" + chart[0] + "?asOf=" + day);
            Map<String, String> amounts = new TreeMap<>();
            report.get("accounts").forEach(a -> amounts.put(a.get("balaccId").asString(), plain(a.get("amount"))));
            assertThat(amounts).containsEntry(chart[1], "10010.0456").containsEntry(chart[2], "10014.0456")
                    .containsEntry(chart[3], "4.00");
            assertThat(report.get("balanced").asBoolean()).as(chart[0] + " trial balance").isTrue();
        }

        // Rejected before anything is claimed.
        assertRejected(bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", bondBuy, ISIN, day), "ACCRUED_INTEREST applies to bonds only, not EQUITY");
        assertRejected(bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", "{\"PRINCIPAL\": 1.00, \"QUANTITY\": 1.23456}", fund, day),
                "QUANTITY must be positive, below 1E17, with at most 4 decimals");
        assertRejected(bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", "{\"PRINCIPAL\": 1.234, \"QUANTITY\": 1}", fund, day),
                "PRINCIPAL must be positive, below 1E17, with at most 2 decimals");
        assertRejected(bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", fundBuy, "XS9999999999", day), "not in the security master");
        assertRejected(bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", fundBuy, future, day), "SEC_BUY does not trade FUTURE");
        assertRejected(bookInstrument("I-X", "VAR_MARGIN_IN", "BOOKED", "{\"VARIATION_MARGIN\": 1.00}", ISIN, day), "does not trade EQUITY");
        assertRejected(bookInstrument("I-X", "FUT_BUY", "BOOKED", "{\"QUANTITY\": 1}", null, day), "FUT_BUY requires an assetId");
        assertRejected(bookInstrument("I-X", "OPT_BUY", "BOOKED", "{\"QUANTITY\": 1}", option, day), "requires book kind(s) [PREMIUM]");
        assertRejected(bookInstrument("I-X", "FUT_BUY", "BOOKED", "{\"QUANTITY\": 1.5}", future, day), "FUTURE contracts must be whole");
        // An order is one business type, and its settlement settles what its trade date booked.
        assertRejected(bookInstrument("I-FUND-S", "SEC_BUY", "BOOKED", fundSell, fund, day), "is a SEC_SELL, not a SEC_BUY");
        assertBooked(bookInstrument("I-Y", "SEC_BUY", "TEMP_BOOKED", bondBuy, bond, day));
        assertRejected(bookInstrument("I-Y", "SEC_BUY", "BOOKED", "{\"PRINCIPAL\": 9850.00, \"QUANTITY\": 10000}", bond, day),
                "must settle what its TEMP_BOOKED booked");
        assertBooked(bookDirect("I-Y", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}", day));
        assertThat(accountingRows("SELECT count(*) FROM booking_batch WHERE ref_id = 'I-X'")).isZero();

        // Leave nothing behind for the other scenarios.
        LocalDate next = day.plusDays(1);
        Map<String, String> orders = new TreeMap<>(Map.of("I-DEP", "DEPOSIT", "I-BOND", "SEC_BUY", "I-FUND-B", "SEC_BUY",
                "I-FUND-S", "SEC_SELL", "I-FUT", "FUT_BUY", "I-VM-1", "VAR_MARGIN_IN", "I-VM-2", "VAR_MARGIN_OUT",
                "I-OPT-B", "OPT_BUY", "I-OPT-X", "OPT_EXERCISE"));
        for (Map.Entry<String, String> order : orders.entrySet()) {
            assertBooked(bookDirect(order.getKey(), order.getValue(), "REVERSED", "ACC_CLIENT_C", "{}", next));
        }
        assertGl("IFRS_BS_PNL", next, IFRS_EMPTY);
        assertGl("LGAAP_BS_PNL", next, LGAAP_EMPTY);
    }

    private static Map<String, String> ifrs(String... nonZero) {
        return chart(IFRS_ACCOUNTS, nonZero);
    }

    private static Map<String, String> lgaap(String... nonZero) {
        return chart(LGAAP_ACCOUNTS, nonZero);
    }

    /** Every account of a chart at 0.00, except the given (account, amount) pairs. */
    private static Map<String, String> chart(String[] accounts, String... nonZero) {
        Map<String, String> chart = new TreeMap<>();
        for (String account : accounts) {
            chart.put(account, "0.00");
        }
        for (int i = 0; i < nonZero.length; i += 2) {
            chart.put(nonZero[i], nonZero[i + 1]);
        }
        return chart;
    }

    private static void glExec(String... sql) throws SQLException {
        exec("gl", sql);
    }

    private static void accountingExec(String... sql) throws SQLException {
        exec("accounting", sql);
    }

    private static void exec(String db, String... sql) throws SQLException {
        try (Connection c = pg.getDatabase("postgres", db).getConnection(); Statement s = c.createStatement()) {
            for (String statement : sql) {
                s.execute(statement);
            }
        }
    }

    private static HttpResponse<String> bookDirect(String refId, String bizType, String eventStatus,
                                                   String clientAccountId, String amounts) throws Exception {
        return bookDirect(refId, bizType, eventStatus, clientAccountId, amounts, null);
    }

    private static HttpResponse<String> bookDirect(String refId, String bizType, String eventStatus,
                                                   String clientAccountId, String amounts, LocalDate bookingDate) throws Exception {
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": %s, "eventStatus": "%s", "clientAccountId": "%s", "amounts": %s, "bookingDate": %s}"""
                .formatted(refId, bizType == null ? "null" : '"' + bizType + '"', eventStatus, clientAccountId, amounts,
                        bookingDate == null ? "null" : '"' + bookingDate.toString() + '"'));
    }

    private static HttpResponse<String> bookSecurities(String refId, String eventStatus, String amounts,
                                                       LocalDate bookingDate) throws Exception {
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": "SEC_BUY", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": %s, "bookingDate": "%s", "depotId": "DEP_CLIENT_C", "assetId": "%s"}"""
                .formatted(refId, eventStatus, amounts, bookingDate, ISIN));
    }

    private static HttpResponse<String> bookSecurities(String refId, String eventStatus, String depotId, String assetId,
                                                       LocalDate bookingDate) throws Exception {
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": "SEC_BUY", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {"PRINCIPAL": 10000.00, "QUANTITY": 100}, "bookingDate": %s, "depotId": %s, "assetId": "%s"}"""
                .formatted(refId, eventStatus, bookingDate == null ? "null" : '"' + bookingDate.toString() + '"',
                        depotId == null ? "null" : '"' + depotId + '"', assetId));
    }

    private static HttpResponse<String> bookInstrument(String refId, String bizType, String eventStatus, String amounts,
                                                      String assetId, LocalDate bookingDate) throws Exception {
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": "%s", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": %s, "bookingDate": "%s", "depotId": "DEP_CLIENT_C", "assetId": %s}"""
                .formatted(refId, bizType, eventStatus, amounts, bookingDate, assetId == null ? "null" : '"' + assetId + '"'));
    }

    /** posId -> "contractual/actual" as of the end of {@code asOf}. */
    private static Map<String, String> positions(String pko, LocalDate asOf) throws Exception {
        Map<String, String> byPos = new TreeMap<>();
        for (JsonNode p : getJson(url(accounting) + "/positions?pko=" + pko + "&asOf=" + asOf)) {
            byPos.put(p.get("posId").asString(), plain(p.get("contractualBalance")) + "/" + plain(p.get("actualBalance")));
        }
        return byPos;
    }

    /** At least 2 decimals, more only where a quantity has them (fund units). */
    private static String plain(JsonNode amount) {
        BigDecimal value = amount.decimalValue();
        return value.setScale(Math.max(2, value.stripTrailingZeros().scale())).toPlainString();
    }

    private static JsonNode getJson(String uri) throws Exception {
        HttpResponse<String> res = get(uri);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        return JSON.readTree(res.body());
    }

    private static void assertBooked(HttpResponse<String> res) {
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
    }

    private static void assertRejected(HttpResponse<String> res, String reason) {
        assertThat(res.statusCode()).as(res.body()).isEqualTo(422);
        assertThat(res.body()).contains(reason);
    }

    private static long accountingRows(String sql) throws SQLException {
        try (Connection c = pg.getDatabase("postgres", "accounting").getConnection();
             Statement s = c.createStatement(); var rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static ConfigurableApplicationContext boot(Class<?> app, String configName, String db, String accountingUrl) {
        return new SpringApplicationBuilder(app).run(
                "--spring.config.name=" + configName,
                "--server.port=0",
                "--spring.datasource.url=" + pg.getJdbcUrl("postgres", db),
                "--spring.datasource.username=postgres",
                "--spring.datasource.password=",
                "--accounting.url=" + (accountingUrl == null ? "" : accountingUrl),
                // the test computes its dates with LocalDate.now(), so the business calendar must use the same zone
                "--accounting.business-zone=" + java.time.ZoneId.systemDefault());
    }

    private static String url(ConfigurableApplicationContext ctx) {
        return "http://localhost:" + ctx.getEnvironment().getProperty("local.server.port");
    }




    private static void assertGl(String balstruId, LocalDate asOf, Map<String, String> expected) throws Exception {
        JsonNode report = getJson(url(gl) + "/gl/" + balstruId + (asOf == null ? "" : "?asOf=" + asOf));
        Map<String, String> actual = new TreeMap<>();
        for (JsonNode account : report.get("accounts")) {
            actual.put(account.get("balaccId").asString(), plain(account.get("amount")));
        }
        assertThat(actual).as(balstruId + " as of " + asOf).isEqualTo(new TreeMap<>(expected));
        assertThat(report.get("balanced").asBoolean()).as(balstruId + " trial balance").isTrue();
        assertThat(report.get("assets").decimalValue()).isEqualByComparingTo(new BigDecimal(expected.get(
                balstruId.startsWith("IFRS") ? "1000" : "A000")));
    }

    private static HttpResponse<String> post(String uri, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(uri))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String uri) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(uri)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
