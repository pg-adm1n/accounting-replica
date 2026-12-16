package dev.replica.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.replica.accounting.AccountingApplication;
import dev.replica.gl.GlApplication;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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

    private static final String[] IFRS_ACCOUNTS = {
        "1000", "1010", "1020", "2000", "2010", "2020", "4000", "4010", "4020", "9000", "9010",
        "9020", "9030"
    };
    private static final String[] LGAAP_ACCOUNTS = {
        "A000", "A100", "A200", "L000", "L100", "P000", "P100", "P200", "O000", "O100", "O200",
        "O300"
    };
    private static final Map<String, String> IFRS_EMPTY = ifrs();
    private static final Map<String, String> IFRS_AFTER_DEPOSIT =
            ifrs("1000", "10000.00", "1010", "10000.00", "2000", "10000.00", "2010", "10000.00");
    private static final Map<String, String> IFRS_TRADE_DATE =
            ifrs(
                    "1000",
                    "12015.00",
                    "1010",
                    "10000.00",
                    "1020",
                    "2015.00",
                    "2000",
                    "12000.00",
                    "2010",
                    "10000.00",
                    "2020",
                    "2000.00",
                    "4000",
                    "15.00",
                    "4010",
                    "15.00");
    private static final Map<String, String> IFRS_SETTLED =
            ifrs(
                    "1000",
                    "10015.00",
                    "1010",
                    "8000.00",
                    "1020",
                    "2015.00",
                    "2000",
                    "10000.00",
                    "2010",
                    "10000.00",
                    "4000",
                    "15.00",
                    "4010",
                    "15.00");
    private static final Map<String, String> LGAAP_AFTER_DEPOSIT =
            lgaap("A000", "10000.00", "A100", "10000.00", "L000", "10000.00", "L100", "10000.00");
    private static final Map<String, String> LGAAP_EMPTY = lgaap();
    private static final Map<String, String> LGAAP_SETTLED =
            lgaap(
                    "A000",
                    "10015.00",
                    "A100",
                    "8000.00",
                    "A200",
                    "2015.00",
                    "L000",
                    "10000.00",
                    "L100",
                    "10000.00",
                    "P000",
                    "15.00",
                    "P100",
                    "15.00");
    private static final String WIRE_AMOUNTS = "{\"PRINCIPAL\": 2000.00, \"FEE\": 15.00}";

    private static EmbeddedPostgres pg;
    private static ConfigurableApplicationContext accounting;
    private static ConfigurableApplicationContext gl;

    @BeforeAll
    static void start() throws Exception {
        pg = EmbeddedPostgres.builder().start();
    }

    @BeforeEach
    void isolate(org.junit.jupiter.api.TestInfo test) throws Exception {
        try (Connection c = pg.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            for (String db : new String[] {"accounting", "gl"}) {
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        }
        scheduled = test.getTestMethod().orElseThrow().getName().startsWith("scheduledClose");
        secure = test.getTestMethod().orElseThrow().isAnnotationPresent(Secured.class);
        accounting = null;
        gl = null;
        if (test.getTestMethod().orElseThrow().isAnnotationPresent(LegacyDatabase.class)) return;
        accounting =
                boot(
                        AccountingApplication.class,
                        AccountingApplication.CONFIG_NAME,
                        "accounting",
                        null);
        gl = boot(GlApplication.class, GlApplication.CONFIG_NAME, "gl", url(accounting));
    }

    @AfterEach
    void closeApps() {
        for (ConfigurableApplicationContext ctx :
                new ConfigurableApplicationContext[] {gl, accounting}) {
            if (ctx != null) {
                ctx.close();
            }
        }
    }

    @AfterAll
    static void stop() throws Exception {
        if (pg != null) {
            pg.close();
        }
    }

    @Test
    void depositWireOutSettleAndStorno() throws Exception {
        assertBooked(
                bookDirect(
                        "ORD-1",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 10000.00}",
                        DEPOSIT_DAY));
        assertBooked(
                bookDirect(
                        WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, TRADE_DAY));

        // Stage 1, trade date: IFRS books the overdraft, suspense and fee; Local GAAP waits for
        // settlement.
        assertGl("IFRS_BS_PNL", null, IFRS_TRADE_DATE);
        assertGl("LGAAP_BS_PNL", null, LGAAP_AFTER_DEPOSIT);

        // Replaying a booking posts nothing and changes no balance.
        HttpResponse<String> replay =
                bookDirect(
                        WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, TRADE_DAY);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        assertGl("IFRS_BS_PNL", null, IFRS_TRADE_DATE);
        // A "replay" asking for something else is not a replay.
        assertThat(
                        bookDirect(
                                        WIRE,
                                        "WIRE_OUT",
                                        "TEMP_BOOKED",
                                        "ACC_CLIENT_B",
                                        "{\"PRINCIPAL\": 2001.00, \"FEE\": 15.00}",
                                        TRADE_DAY)
                                .statusCode())
                .isEqualTo(409);

        assertBooked(
                bookDirect(
                        WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS, SETTLEMENT_DAY));

        // Stage 2, settlement: both standards converge, each with its own account codes.
        assertGl("IFRS_BS_PNL", null, IFRS_SETTLED);
        assertGl("LGAAP_BS_PNL", null, LGAAP_SETTLED);

        // An order's journal never goes back in time.
        assertRejected(
                bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}", TRADE_DAY),
                "before " + SETTLEMENT_DAY);
        assertBooked(bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}"));

        // Stage 3, Storno across both PKOs: back to the state after the deposit.
        assertGl("IFRS_BS_PNL", null, IFRS_AFTER_DEPOSIT);
        assertGl("LGAAP_BS_PNL", null, LGAAP_AFTER_DEPOSIT);

        // A reversed order is closed: nothing booked now could ever be reversed. A repeated Storno
        // is a no-op.
        assertRejected(
                bookDirect(WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS),
                "already reversed");
        HttpResponse<String> stornoAgain =
                bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}");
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

        // Drill-down: overdraft account -> the position behind it and the rule side it matched ->
        // its journal lines.
        JsonNode overdraft = getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1020?asOf=" + TRADE_DAY);
        assertThat(overdraft.get("amount").decimalValue()).isEqualByComparingTo("2015.00");
        assertThat(overdraft.get("contributions")).hasSize(1);
        JsonNode cli = overdraft.get("contributions").get(0);
        assertThat(cli.get("posId").asString()).isEqualTo("POS_IFRS_CLI_B");
        assertThat(cli.get("ruleSide").asString()).isEqualTo("DEBIT");
        // The client account gets one total line per event; the components sit on the net position.
        List<JsonNode> cliLines = new ArrayList<>();
        getJson(url(accounting) + "/bookings?posId=POS_IFRS_CLI_B&asOf=" + TRADE_DAY)
                .forEach(
                        line -> {
                            if (WIRE.equals(line.get("refId").asString())) {
                                cliLines.add(line);
                            }
                        });
        assertThat(cliLines).hasSize(1);
        assertThat(cliLines.get(0).get("bookKind").asString()).isEqualTo("TOTAL");
        assertThat(cliLines.get(0).get("contractualDelta").decimalValue())
                .isEqualByComparingTo("2015.00");
        assertThat(cliLines.get(0).get("bookingDate").asString()).isEqualTo(TRADE_DAY.toString());
        // An owner account drills into every leaf below it.
        assertThat(
                        getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1000?asOf=" + TRADE_DAY)
                                .get("contributions"))
                .hasSize(2);
        // The whole order across both PKOs: 14 IFRS + 6 Local GAAP lines (primary, total,
        // secondary),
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
     * Client C buys 100 units of a security for 10,000 USD: trade date (TEMP_BOOKED) then
     * settlement (BOOKED). Dated before the other scenario, so each as-of view below sees only this
     * case.
     */
    @Test
    void securitiesBuyTradeDateThenSettlement() throws Exception {
        LocalDate deposit = LocalDate.now().minusDays(6);
        LocalDate tradeDate = LocalDate.now().minusDays(5);
        LocalDate settlementDate = LocalDate.now().minusDays(4);
        assertBooked(
                bookDirect(
                        "SEC-DEP",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_C",
                        "{\"PRINCIPAL\": 10000.00}",
                        deposit));
        assertBooked(bookSecurities("SEC-1", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, tradeDate));

        // Trade date: IFRS (contractual) owes 10,000 to the market via suspense; Local GAAP waits
        // for settlement.
        // Off balance (in quantities): the bank is owed 100 units at the custodian and owes them to
        // the client.
        assertGl(
                "IFRS_BS_PNL",
                tradeDate,
                ifrs(
                        "1000",
                        "10000.00",
                        "1010",
                        "10000.00",
                        "2000",
                        "10000.00",
                        "2020",
                        "10000.00",
                        "9010",
                        "100.00",
                        "9020",
                        "100.00"));
        assertGl("LGAAP_BS_PNL", tradeDate, LGAAP_AFTER_DEPOSIT);

        assertBooked(bookSecurities("SEC-1", "BOOKED", "DEP_CLIENT_C", ISIN, settlementDate));

        // Settlement: the cash has left the nostro; the securities are custody holdings, off the
        // bank's balance sheet.
        assertGl("IFRS_BS_PNL", settlementDate, ifrs("9010", "100.00", "9020", "100.00"));
        assertGl("LGAAP_BS_PNL", settlementDate, lgaap("O100", "100.00", "O200", "100.00"));

        // Positions (debit-positive): the client is owed 100 units in custody, the bank holds them
        // at the custodian.
        String clientDepot = "/DEP_CLIENT_C/" + ISIN;
        String custodian = "/DEP_CUSTODIAN/" + ISIN;
        Map<String, String> ifrsTrade = positions("IFRS_PKO", tradeDate);
        assertThat(ifrsTrade)
                .containsEntry("IFRS_PKO" + clientDepot, "-100.00/0.00")
                .containsEntry("IFRS_PKO" + custodian, "100.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "0.00/-10000.00")
                .containsEntry("POS_IFRS_SUSP", "-10000.00/0.00");
        Map<String, String> ifrsSettled = positions("IFRS_PKO", settlementDate);
        assertThat(ifrsSettled)
                .containsEntry("IFRS_PKO" + clientDepot, "-100.00/-100.00")
                .containsEntry("IFRS_PKO" + custodian, "100.00/100.00")
                .containsEntry("POS_IFRS_CLI_C", "0.00/0.00")
                .containsEntry("POS_IFRS_SUSP", "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", tradeDate))
                .containsEntry("LOCAL_GAAP_PKO" + clientDepot, "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", settlementDate))
                .containsEntry("LOCAL_GAAP_PKO" + clientDepot, "-100.00/-100.00")
                .containsEntry("LOCAL_GAAP_PKO" + custodian, "100.00/100.00")
                .containsEntry("POS_LGAAP_CLI_C", "0.00/0.00");

        // A securities leg needs a depot and a security, and never lands on a cash account.
        assertRejected(
                bookSecurities("SEC-2", "TEMP_BOOKED", null, ISIN, null),
                "depotId and assetId are required");
        assertRejected(
                bookSecurities("SEC-2", "TEMP_BOOKED", "DEP_CLIENT_C", "USD", null),
                "is not in the security master");
        assertRejected(
                bookSecurities("SEC-2", "TEMP_BOOKED", "ACC_CLIENT_C", ISIN, null),
                "is not a client depot");
        assertRejected(
                bookSecurities("SEC-2", "TEMP_BOOKED", "DEP/CLIENT_C", ISIN, null),
                "is not a client depot");
        // Both legs are required: cash without securities (or the reverse) would give value away.
        assertRejected(
                post(
                        url(accounting) + "/bookings",
                        """
                        {"refId": "SEC-2", "bizType": "SEC_BUY", "eventStatus": "TEMP_BOOKED", "clientAccountId": "ACC_CLIENT_C",
                         "amounts": {"PRINCIPAL": 10000.00}, "depotId": "DEP_CLIENT_C", "assetId": "%s"}"""
                                .formatted(ISIN)),
                "requires book kind(s) [QUANTITY]");
        // Settlement must hit the depot and security of its trade date (checked on an order not yet
        // settled).
        assertBooked(bookSecurities("SEC-4", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, deposit));
        assertRejected(
                bookSecurities("SEC-4", "BOOKED", "DEP_CLIENT_C", "XS0000000002", deposit),
                "must settle what its TEMP_BOOKED booked");
        assertBooked(
                post(
                        url(accounting) + "/bookings",
                        """
                        {"refId": "SEC-4", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                         "amounts": {}, "bookingDate": "%s"}"""
                                .formatted(deposit)));

        // Storno of a full buy, both PKOs, on one day before the case above: 20 lines, each
        // mirrored once.
        LocalDate stornoDay = deposit;
        assertBooked(bookSecurities("SEC-3", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(bookSecurities("SEC-3", "BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(
                post(
                        url(accounting) + "/bookings",
                        """
                        {"refId": "SEC-3", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                         "amounts": {}, "bookingDate": "%s"}"""
                                .formatted(stornoDay)));
        assertThat(getJson(url(accounting) + "/bookings?refId=SEC-3")).hasSize(40);
        assertThat(positions("IFRS_PKO", stornoDay))
                .containsEntry("IFRS_PKO" + clientDepot, "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "-10000.00/-10000.00");
        assertThat(positions("LOCAL_GAAP_PKO", stornoDay))
                .containsEntry("LOCAL_GAAP_PKO" + custodian, "0.00/0.00");

        // Leave nothing behind for the other scenarios' live views (custody now shows off balance).
        assertBooked(
                bookDirect("SEC-1", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}", settlementDate));
        assertBooked(
                bookDirect("SEC-DEP", "DEPOSIT", "REVERSED", "ACC_CLIENT_C", "{}", settlementDate));
        assertGl("IFRS_BS_PNL", settlementDate, IFRS_EMPTY);
        assertGl("LGAAP_BS_PNL", settlementDate, LGAAP_EMPTY);
    }

    @Test
    void accountingRejectsBookingsThatWouldPostNothingOrTheWrongThing() throws Exception {
        // Each case must be rejected with nothing claimed: a later valid booking for the same ref
        // still posts.
        assertRejected(
                bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{}"),
                "requires book kind(s) [PRINCIPAL]");
        assertRejected(
                bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCPAL\": 1.00}"),
                "requires book kind(s) [PRINCIPAL]");
        assertRejected(
                bookDirect(
                        "V-1",
                        "WIRE_OUT",
                        "TEMP_BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 1.00, \"PRINCPAL\": 1.00}"),
                "PRINCPAL");
        assertRejected(
                bookDirect(
                        "V-1",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 1.00, \"FEE\": 1.00}"),
                "FEE");
        assertRejected(
                bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_FEE_INC", "{\"PRINCIPAL\": 1.00}"),
                "not a client account");
        assertRejected(
                bookDirect(
                        "V-1",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 100000000000000000.00}"),
                "below 1E17");
        assertRejected(
                bookDirect(
                        "V-1", "DEPOSIT", "TEMP_BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"),
                "No PKO routing");
        assertRejected(
                bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_UNKNOWN", "{\"PRINCIPAL\": 1.00}"),
                "No position for account ACC_UNKNOWN");
        assertRejected(
                bookDirect("V-1", null, "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"),
                "required");
        assertRejected(
                bookDirect(
                        "V-1",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 1.00}",
                        LocalDate.now().plusDays(1)),
                "must be between");
        assertRejected(
                bookDirect(
                        "V-1",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 1.00}",
                        LocalDate.of(1999, 12, 31)),
                "must be between");
        assertRejected(
                bookDirect("V-1", "DEPOSIT", "REBOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}"),
                "reserved for rebooks");
        assertThat(accountingRows("SELECT count(*) FROM booking_batch WHERE ref_id = 'V-1'"))
                .isZero();
    }

    @Test
    void journalIsAppendOnly() throws Exception {
        try (Connection c = pg.getDatabase("postgres", "accounting").getConnection();
                Statement s = c.createStatement()) {
            for (String sql :
                    new String[] {
                        "DELETE FROM booking_tx",
                        "UPDATE booking_tx SET book_kind = book_kind",
                        "TRUNCATE booking_tx CASCADE"
                    }) {
                assertThatThrownBy(() -> s.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");
            }
        }
    }

    @Test
    void pkoCodesMustNameAKnownPko() throws Exception {
        try (Connection c = pg.getDatabase("postgres", "accounting").getConnection();
                Statement s = c.createStatement()) {
            for (String sql :
                    new String[] {
                        "INSERT INTO pko_routing (biz_type, event_status, pko_code) VALUES"
                            + " ('DEPOSIT', 'BOOKED', 'IFRS')",
                        "INSERT INTO primary_rule (pko_code, biz_type, event_status, book_kind,"
                            + " target_role, side, affects_contractual, affects_actual) VALUES"
                            + " ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL', 'CLIENT_ACC', 'CR',"
                            + " TRUE, TRUE)",
                        "INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind,"
                            + " dest_role) VALUES ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL',"
                            + " 'BANK_CASH')",
                        "INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES"
                            + " ('POS_X', 'ACC_X', 'IFRS', 'CLIENT_CASH')",
                        "INSERT INTO booking_batch (ref_id, pko_code, event_status) VALUES ('X-1',"
                            + " 'IFRS', 'BOOKED')"
                    }) {
                assertThatThrownBy(() -> s.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("_pko_fk");
            }
        }
    }

    /**
     * Balance Engine on its own days (booked 10 days ago, reversed 9 days ago, so other scenarios
     * never see it): ledger containers of one position type on different leaves, custody securities
     * off balance, accounts presented by their own debit/credit side, and accounts closed rather
     * than deleted.
     */
    @Test
    void balanceEngineSidesContainersAndOffBalance() throws Exception {
        LocalDate day = LocalDate.now().minusDays(10);
        assertBooked(
                bookDirect(
                        "G-DEP",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\": 20000.00}",
                        day));
        String buyWithFee = "{\"PRINCIPAL\": 10000.00, \"FEE\": 25.00, \"QUANTITY\": 100}";
        assertBooked(bookSecurities("G-SEC", "TEMP_BOOKED", buyWithFee, day));
        assertBooked(bookSecurities("G-SEC", "BOOKED", buyWithFee, day));

        // Securities commission lands on its own ledger container (4020), apart from payment fees
        // (4010).
        assertGl(
                "IFRS_BS_PNL",
                day,
                ifrs(
                        "1000",
                        "20025.00",
                        "1010",
                        "10000.00",
                        "1020",
                        "10025.00",
                        "2000",
                        "20000.00",
                        "2010",
                        "20000.00",
                        "4000",
                        "25.00",
                        "4020",
                        "25.00",
                        "9010",
                        "100.00",
                        "9020",
                        "100.00"));
        assertGl(
                "LGAAP_BS_PNL",
                day,
                lgaap(
                        "A000",
                        "20025.00",
                        "A100",
                        "10000.00",
                        "A200",
                        "10025.00",
                        "L000",
                        "20000.00",
                        "L100",
                        "20000.00",
                        "P000",
                        "25.00",
                        "P200",
                        "25.00",
                        "O100",
                        "100.00",
                        "O200",
                        "100.00"));
        JsonNode commission =
                getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/4020?asOf=" + day).get("contributions");
        assertThat(commission).hasSize(1);
        assertThat(commission.get(0).get("accountId").asString()).isEqualTo("ACC_FEE_SEC");
        assertThat(commission.get(0).get("posType").asString()).isEqualTo("FEE_INCOME");
        JsonNode custody =
                getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/9020?asOf=" + day).get("contributions");
        assertThat(custody).hasSize(1);
        assertThat(custody.get(0).get("asset").asString()).isEqualTo(ISIN);
        assertThat(custody.get(0).get("presentedAmount").decimalValue())
                .isEqualByComparingTo("100.00");

        // A debit-side (expense) account under a credit-side P&L owner: the owner shows income
        // minus expense.
        glExec(
                "INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES"
                    + " ('TEST_SIDES', 'sides', 'IFRS_PKO', 'CONTRACTUAL')",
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
        assertThat(amounts)
                .containsEntry("EXP", "10000.00")
                .containsEntry("INC", "25.00")
                .containsEntry("P", "-9975.00")
                .containsEntry("O", "0.00");
        assertThat(sides.get("balanced").asBoolean()).isTrue();

        // A used account is closed, not deleted; positions it held then show up as unmapped.
        try (Connection c = pg.getDatabase("postgres", "gl").getConnection();
                Statement s = c.createStatement()) {
            assertThatThrownBy(
                            () ->
                                    s.execute(
                                            "DELETE FROM balacc WHERE balstru_id = 'TEST_SIDES' AND"
                                                + " balacc_id = 'INC'"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("closed, not deleted");
            assertThatThrownBy(() -> s.execute("TRUNCATE balacc CASCADE"))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("closed, not deleted");
        }
        // Off-balance accounts never sit under a balance-sheet owner: that would put quantities
        // into money totals.
        glExec(
                "INSERT INTO balstru (balstru_id, name, pko_code, balance_basis) VALUES"
                    + " ('TEST_MIX', 'mixed', 'IFRS_PKO', 'CONTRACTUAL')",
                "INSERT INTO balacc (balstru_id, balacc_id, parent_id, name, node_type, category,"
                    + " cred_deb) VALUES ('TEST_MIX', 'A', NULL, 'assets', 'OWNER', 'ASSET', 'D'),"
                    + " ('TEST_MIX', 'A9', 'A', 'custody', 'LEAF', 'OFF_BALANCE', 'D')");
        HttpResponse<String> mixed = get(url(gl) + "/gl/TEST_MIX?asOf=" + day);
        assertThat(mixed.statusCode()).isEqualTo(500);
        assertThat(mixed.body()).contains("mixes off-balance and balance-sheet accounts");
        glExec(
                "UPDATE balacc SET closed = TRUE WHERE balstru_id = 'TEST_SIDES' AND balacc_id ="
                    + " 'INC'");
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

        String setDest =
                "UPDATE booking_rule SET dest_role = '%s' WHERE pko_code = 'IFRS_PKO' AND biz_type"
                    + " = 'WIRE_OUT' AND event_status = 'TEMP_BOOKED' AND book_kind = 'FEE'";
        accountingExec(setDest.formatted("SEC_FEE_INCOME"));
        HttpResponse<String> rebooked;
        try {
            rebooked = post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, "");
        } finally {
            accountingExec(setDest.formatted("FEE_INCOME"));
        }
        assertBooked(rebooked);
        assertThat(JSON.readTree(rebooked.body()).get("eventStatus").asString())
                .isEqualTo("REBOOKED");
        // The fee moved to the destination in force at rebook time; the client's total is
        // unchanged.
        assertThat(positions("IFRS_PKO", day))
                .containsEntry("POS_IFRS_FEE", "0.00/0.00")
                .containsEntry("POS_IFRS_FEE_SEC", "-7.00/0.00")
                .containsEntry("POS_IFRS_CLI_B", "307.00/0.00")
                .containsEntry("POS_IFRS_NET", "0.00/0.00");
        // Generation 0 (6 lines) is mirrored under REBOOKED; generation 1 books the event again (6
        // lines).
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
        String feeRule =
                " WHERE pko_code = 'IFRS_PKO' AND biz_type = 'WIRE_OUT' AND event_status ="
                    + " 'TEMP_BOOKED' AND book_kind = '%s'";
        try {
            accountingExec(
                    "UPDATE booking_rule SET dest_role = 'NET_POSITION'"
                            + feeRule.formatted("FEE"));
            assertRejected(
                    post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, ""),
                    "cannot be a secondary destination");
            accountingExec(
                    "UPDATE booking_rule SET dest_role = 'FEE_INCOME', book_kind = 'FEE_X'"
                            + feeRule.formatted("FEE"));
            assertRejected(
                    post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + day, ""),
                    "No secondary booking rule for book kind FEE");
        } finally {
            accountingExec(
                    "UPDATE booking_rule SET dest_role = 'FEE_INCOME', book_kind = 'FEE' WHERE"
                        + " pko_code = 'IFRS_PKO' AND biz_type = 'WIRE_OUT' AND event_status ="
                        + " 'TEMP_BOOKED' AND book_kind IN ('FEE', 'FEE_X')");
        }
        assertThat(getJson(url(accounting) + "/bookings?refId=R-1")).hasSize(18);

        // A replay of the rebooked event is still a no-op; the next event books into the new
        // generation.
        HttpResponse<String> replay =
                bookDirect("R-1", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", amounts, day);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        LocalDate next = day.plusDays(1);
        assertBooked(bookDirect("R-1", "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", amounts, next));
        assertBooked(bookDirect("R-1", "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}", next));
        assertThat(positions("IFRS_PKO", next))
                .containsEntry("POS_IFRS_FEE_SEC", "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_B", "0.00/0.00");

        assertRejected(
                post(url(accounting) + "/bookings/R-1/rebook?bookingDate=" + next, ""),
                "already reversed");
        assertRejected(post(url(accounting) + "/bookings/R-NONE/rebook", ""), "Nothing to rebook");
    }

    /**
     * Instrument types on their own days (booked 16 days ago, all reversed 15 days ago): a bond
     * with accrued interest, fund units to 4 decimals, a sell, a future with variation margin, and
     * an option bought and exercised.
     */
    @Test
    void instrumentTypesBondFundSellFuturesOptions() throws Exception {
        LocalDate day = LocalDate.now().minusDays(16);
        String bond = "XS0000000002";
        String fund = "LU0000000003";
        String future = "FUT_IDX_2703";
        String option = "OPT_IDX_2703_C100";
        assertBooked(
                bookDirect(
                        "I-DEP",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_C",
                        "{\"PRINCIPAL\": 100000.00}",
                        day));
        String bondBuy =
                "{\"PRINCIPAL\": 9850.00, \"ACCRUED_INTEREST\": 120.00, \"QUANTITY\": 10000}";
        assertBooked(bookInstrument("I-BOND", "SEC_BUY", "TEMP_BOOKED", bondBuy, bond, day));
        assertBooked(bookInstrument("I-BOND", "SEC_BUY", "BOOKED", bondBuy, bond, day));
        String fundBuy = "{\"PRINCIPAL\": 1234.56, \"QUANTITY\": 12.3456}";
        assertBooked(bookInstrument("I-FUND-B", "SEC_BUY", "TEMP_BOOKED", fundBuy, fund, day));
        assertBooked(bookInstrument("I-FUND-B", "SEC_BUY", "BOOKED", fundBuy, fund, day));
        String fundSell = "{\"PRINCIPAL\": 230.00, \"FEE\": 1.50, \"QUANTITY\": 2.3}";
        assertBooked(bookInstrument("I-FUND-S", "SEC_SELL", "TEMP_BOOKED", fundSell, fund, day));
        assertBooked(bookInstrument("I-FUND-S", "SEC_SELL", "BOOKED", fundSell, fund, day));
        assertBooked(
                bookInstrument(
                        "I-FUT",
                        "FUT_BUY",
                        "BOOKED",
                        "{\"QUANTITY\": 3, \"FEE\": 6.00}",
                        future,
                        day));
        assertBooked(
                bookInstrument(
                        "I-VM-1",
                        "VAR_MARGIN_IN",
                        "BOOKED",
                        "{\"VARIATION_MARGIN\": 1500.00}",
                        future,
                        day));
        assertBooked(
                bookInstrument(
                        "I-VM-2",
                        "VAR_MARGIN_OUT",
                        "BOOKED",
                        "{\"VARIATION_MARGIN\": 400.00}",
                        future,
                        day));
        assertBooked(
                bookInstrument(
                        "I-OPT-B",
                        "OPT_BUY",
                        "BOOKED",
                        "{\"QUANTITY\": 2, \"PREMIUM\": 800.00}",
                        option,
                        day));
        assertBooked(
                bookInstrument(
                        "I-OPT-X",
                        "OPT_EXERCISE",
                        "BOOKED",
                        "{\"QUANTITY\": 1, \"PRINCIPAL\": 300.00}",
                        option,
                        day));

        // Client cash: -100000 + 9970 + 1234.56 - 228.50 + 6 - 1500 + 400 + 800 - 300, on both
        // bases once settled.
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
        assertThat(positions("IFRS_PKO", day))
                .containsEntry("POS_IFRS_CLI_C", "-89617.94/-89617.94")
                .containsEntry("POS_IFRS_SUSP", "0.00/0.00")
                .containsEntry("POS_IFRS_NET", "0.00/0.00");
        assertThat(positions("LOCAL_GAAP_PKO", day))
                .containsEntry("POS_LGAAP_CLI_C", "-89617.94/-89617.94");
        // Off balance: bank custody (bond + fund) and clearing-house contracts against everything
        // the client holds.
        for (String[] chart :
                new String[][] {
                    {"IFRS_BS_PNL", "9010", "9020", "9030"},
                    {"LGAAP_BS_PNL", "O100", "O200", "O300"}
                }) {
            JsonNode report = getJson(url(gl) + "/gl/" + chart[0] + "?asOf=" + day);
            Map<String, String> amounts = new TreeMap<>();
            report.get("accounts")
                    .forEach(
                            a -> amounts.put(a.get("balaccId").asString(), plain(a.get("amount"))));
            assertThat(amounts)
                    .containsEntry(chart[1], "10010.0456")
                    .containsEntry(chart[2], "10014.0456")
                    .containsEntry(chart[3], "4.00");
            assertThat(report.get("balanced").asBoolean()).as(chart[0] + " trial balance").isTrue();
        }

        // Rejected before anything is claimed.
        assertRejected(
                bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", bondBuy, ISIN, day),
                "ACCRUED_INTEREST applies to bonds only, not EQUITY");
        assertRejected(
                bookInstrument(
                        "I-X",
                        "SEC_BUY",
                        "TEMP_BOOKED",
                        "{\"PRINCIPAL\": 1.00, \"QUANTITY\": 1.23456}",
                        fund,
                        day),
                "QUANTITY must be positive, below 1E17, with at most 4 decimals");
        assertRejected(
                bookInstrument(
                        "I-X",
                        "SEC_BUY",
                        "TEMP_BOOKED",
                        "{\"PRINCIPAL\": 1.234, \"QUANTITY\": 1}",
                        fund,
                        day),
                "PRINCIPAL must be positive, below 1E17, with at most 2 decimals");
        assertRejected(
                bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", fundBuy, "XS9999999999", day),
                "not in the security master");
        assertRejected(
                bookInstrument("I-X", "SEC_BUY", "TEMP_BOOKED", fundBuy, future, day),
                "SEC_BUY does not trade FUTURE");
        assertRejected(
                bookInstrument(
                        "I-X",
                        "VAR_MARGIN_IN",
                        "BOOKED",
                        "{\"VARIATION_MARGIN\": 1.00}",
                        ISIN,
                        day),
                "does not trade EQUITY");
        assertRejected(
                bookInstrument("I-X", "FUT_BUY", "BOOKED", "{\"QUANTITY\": 1}", null, day),
                "FUT_BUY requires an assetId");
        assertRejected(
                bookInstrument("I-X", "OPT_BUY", "BOOKED", "{\"QUANTITY\": 1}", option, day),
                "requires book kind(s) [PREMIUM]");
        assertRejected(
                bookInstrument("I-X", "FUT_BUY", "BOOKED", "{\"QUANTITY\": 1.5}", future, day),
                "FUTURE contracts must be whole");
        // An order is one business type, and its settlement settles what its trade date booked.
        assertRejected(
                bookInstrument("I-FUND-S", "SEC_BUY", "BOOKED", fundSell, fund, day),
                "is a SEC_SELL, not a SEC_BUY");
        assertBooked(bookInstrument("I-Y", "SEC_BUY", "TEMP_BOOKED", bondBuy, bond, day));
        assertRejected(
                bookInstrument(
                        "I-Y",
                        "SEC_BUY",
                        "BOOKED",
                        "{\"PRINCIPAL\": 9850.00, \"QUANTITY\": 10000}",
                        bond,
                        day),
                "must settle what its TEMP_BOOKED booked");
        assertBooked(bookDirect("I-Y", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}", day));
        assertThat(accountingRows("SELECT count(*) FROM booking_batch WHERE ref_id = 'I-X'"))
                .isZero();

        // Leave nothing behind for the other scenarios.
        LocalDate next = day.plusDays(1);
        Map<String, String> orders =
                new TreeMap<>(
                        Map.of(
                                "I-DEP",
                                "DEPOSIT",
                                "I-BOND",
                                "SEC_BUY",
                                "I-FUND-B",
                                "SEC_BUY",
                                "I-FUND-S",
                                "SEC_SELL",
                                "I-FUT",
                                "FUT_BUY",
                                "I-VM-1",
                                "VAR_MARGIN_IN",
                                "I-VM-2",
                                "VAR_MARGIN_OUT",
                                "I-OPT-B",
                                "OPT_BUY",
                                "I-OPT-X",
                                "OPT_EXERCISE"));
        // Unwind sales before purchases to preserve the no-short custody invariant.
        for (Map.Entry<String, String> order : new TreeMap<>(orders).descendingMap().entrySet()) {
            assertBooked(
                    bookDirect(
                            order.getKey(),
                            order.getValue(),
                            "REVERSED",
                            "ACC_CLIENT_C",
                            "{}",
                            next));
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
        try (Connection c = pg.getDatabase("postgres", db).getConnection();
                Statement s = c.createStatement()) {
            for (String statement : sql) {
                s.execute(statement);
            }
        }
    }

    private static HttpResponse<String> bookSecurities(
            String refId, String eventStatus, String amounts, LocalDate bookingDate)
            throws Exception {
        return post(
                url(accounting) + "/bookings",
                """
                {"refId": "%s", "bizType": "SEC_BUY", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": %s, "bookingDate": "%s", "depotId": "DEP_CLIENT_C", "assetId": "%s"}"""
                        .formatted(refId, eventStatus, amounts, bookingDate, ISIN));
    }

    private static String api(String path) {
        return url(accounting) + "/positions/" + path;
    }

    private static HttpResponse<String> security(
            String ref, String type, String status, String amounts, String extra) throws Exception {
        return post(
                url(accounting) + "/bookings",
                """
                {"refId":"%s","bizType":"%s","eventStatus":"%s","clientAccountId":"ACC_CLIENT_C",
                "depotId":"DEP_CLIENT_C","assetId":"US0378331005","amounts":%s%s}
                """
                        .formatted(ref, type, status, amounts, extra));
    }

    @Test
    void validatesLifecycleIdentityAndReversals() throws Exception {
        String hundred = "{\"PRINCIPAL\":100}";
        assertRejected(
                bookDirect("W", "WIRE_OUT", "BOOKED", "ACC_CLIENT_A", hundred),
                "Missing TEMP_BOOKED");
        assertRejected(
                bookDirect("W", "WIRE_OUT", "REVERSED", "ACC_CLIENT_A", "{}"), "existing order");
        assertBooked(bookDirect("W", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_A", hundred));
        assertRejected(
                bookDirect("W", "WIRE_OUT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":90}"),
                "Full settlement");
        assertRejected(bookDirect("W", "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}"), "mismatch");
        assertRejected(bookDirect("W", "DEPOSIT", "REVERSED", "ACC_CLIENT_A", "{}"), "mismatch");
        assertThat(
                        bookDirect(
                                        "W",
                                        "WIRE_OUT",
                                        "TEMP_BOOKED",
                                        "ACC_CLIENT_A",
                                        "{\"PRINCIPAL\":90}")
                                .statusCode())
                .isEqualTo(409);
        assertBooked(
                bookDirect(
                        "W", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":100.00}"));
        assertThat(getJson(api("open-items?refId=W")).get(0).get("remaining").decimalValue())
                .isEqualByComparingTo("100");
        assertThat(getJson(api("events?refId=W"))).hasSize(4);
        assertBooked(bookDirect("W", "WIRE_OUT", "REVERSED", "ACC_CLIENT_A", "{}"));
        assertThat(getJson(api("open-items?refId=W"))).isEmpty();
        assertThat(get(url(accounting) + "/positions?pko=TYPO").statusCode()).isEqualTo(422);
        try (var c = pg.getDatabase("postgres", "gl").getConnection();
                var s = c.createStatement()) {
            s.execute("UPDATE balstru SET pko_code='TYPO'");
        }
        assertThat(get(url(gl) + "/gl/IFRS_BS_PNL").statusCode()).isEqualTo(502);
    }

    @Test
    void partialSettlementNetAndCustody() throws Exception {
        String full =
                """
                {"PRINCIPAL":10000,"QUANTITY":100,"FEE":15,"TAX":5,"EXTERNAL_FEE":2}""";
        String part =
                """
                {"PRINCIPAL":6000,"QUANTITY":60,"FEE":15,"TAX":5,"EXTERNAL_FEE":2}""";
        String first = ",\"partial\":true,\"eventId\":\"fill1\"";
        assertBooked(
                security(
                        "P",
                        "SEC_BUY",
                        "TEMP_BOOKED",
                        full,
                        ",\"bookingDate\":\"" + TRADE_DAY + "\""));
        assertRejected(
                security("P", "SEC_BUY", "BOOKED", full.replace(":100,", ":99,"), ""),
                "Full settlement");
        assertRejected(security("P", "SEC_BUY", "BOOKED", part, ",\"partial\":true"), "eventId");
        assertBooked(security("P", "SEC_BUY", "BOOKED", part, first));
        assertBooked(security("P", "SEC_BUY", "BOOKED", part, first));
        assertThat(security("P", "SEC_BUY", "BOOKED", full, first).statusCode()).isEqualTo(409);
        assertRejected(
                security("P", "SEC_BUY", "BOOKED", part, first.replace("fill1", "fill2")),
                "excess");
        var items = getJson(api("open-items?refId=P"));
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("remaining").decimalValue()).isEqualByComparingTo("4000");
        assertThat(items.get(1).get("remaining").decimalValue()).isEqualByComparingTo("40");
        assertThat(getJson(api("open-items?refId=P&asOf=" + TRADE_DAY))).hasSize(5);
        assertBooked(
                security(
                        "P",
                        "SEC_BUY",
                        "BOOKED",
                        "{\"PRINCIPAL\":4000,\"QUANTITY\":40}",
                        ",\"eventId\":\"fill2\""));
        assertThat(getJson(api("open-items?refId=P"))).isEmpty();
        assertThat(getJson(api("net?refId=P&pko=IFRS_PKO"))).hasSize(12);
        assertThat(
                        accountingRows(
                                "SELECT count(*) FROM position_net WHERE book_kind='SWEEP' AND"
                                        + " contractual_delta=-10022"))
                .isOne();
        assertThat(getJson(api("reconciliation?pko=LOCAL_GAAP_PKO"))).isEmpty();
        assertThat(getJson(url(gl) + "/gl/IFRS_BS_PNL").get("balanced").asBoolean()).isTrue();
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("POS_IFRS_CLI_C", "10022.00/10022.00");
        var comparison =
                post(
                        api("reconciliation?pko=IFRS_PKO&asOf=" + LocalDate.now()),
                        "{\"POS_IFRS_BANK\":-10000,\"IFRS_PKO/DEP_CUSTODIAN/US0378331005\":100}");
        assertBooked(comparison);
        assertThat(JSON.readTree(comparison.body())).isEmpty();
        assertBooked(bookDirect("P", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}"));
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("POS_IFRS_CLI_C", "0.00/0.00");
    }

    @Test
    void costLotsDisposalsAndValuation() throws Exception {
        for (String stage : new String[] {"TEMP_BOOKED", "BOOKED"}) {
            assertBooked(
                    security("B1", "SEC_BUY", stage, "{\"PRINCIPAL\":100,\"QUANTITY\":10}", ""));
            assertBooked(
                    security("B2", "SEC_BUY", stage, "{\"PRINCIPAL\":200,\"QUANTITY\":10}", ""));
        }
        assertRejected(
                security("X", "SEC_SELL", "TEMP_BOOKED", "{\"PRINCIPAL\":100,\"QUANTITY\":21}", ""),
                "Insufficient");
        for (String stage : new String[] {"TEMP_BOOKED", "BOOKED"}) {
            assertBooked(
                    security("S", "SEC_SELL", stage, "{\"PRINCIPAL\":300,\"QUANTITY\":12}", ""));
        }
        String filter = "?posId=IFRS_PKO/DEP_CLIENT_C/" + ISIN + "&asOf=" + LocalDate.now();
        var fifo = getJson(api("lots" + filter));
        assertThat(fifo.get("cost").decimalValue()).isEqualByComparingTo("160");
        assertThat(fifo.get("realized").decimalValue()).isEqualByComparingTo("160");
        assertThat(fifo.get("disposals")).hasSize(2);
        assertThat(getJson(api("lots" + filter + "&method=AVERAGE")).get("cost").decimalValue())
                .isEqualByComparingTo("120");
        assertThat(get(api("valuation" + filter)).statusCode()).isEqualTo(422);
        assertBooked(
                post(
                        api("quotes"),
                        """
                        {"asset":"US0378331005","date":"%s","price":30,"currency":"USD","source":"test"}
                        """
                                .formatted(LocalDate.now())));
        assertThat(getJson(api("valuation" + filter)).get("unrealizedUsd").decimalValue())
                .isEqualByComparingTo("80");
        assertRejected(
                bookDirect("B1", "SEC_BUY", "REVERSED", "ACC_CLIENT_C", "{}"), "Insufficient");
        assertBooked(bookDirect("S", "SEC_SELL", "REVERSED", "ACC_CLIENT_C", "{}"));
        assertThat(getJson(api("lots" + filter)).get("cost").decimalValue())
                .isEqualByComparingTo("300");
    }

    @Test
    void currencyControlsAndPeriodCutoff() throws Exception {
        String fx =
                """
                {"refId":"F","eventStatus":"BOOKED","bizType":"FX_SPOT","clientAccountId":"ACC_CLIENT_A",
                 "currency":"USD","counterCurrency":"EUR","amounts":{"PRINCIPAL":110,"COUNTER":100}}
                """;
        assertBooked(post(url(accounting) + "/bookings", fx));
        assertThat(get(url(gl) + "/gl/IFRS_BS_PNL").statusCode()).isEqualTo(502);
        assertBooked(
                post(
                        api("quotes"),
                        """
                        {"asset":"EUR","date":"%s","price":1.1,"currency":"USD","source":"test"}
                        """
                                .formatted(LocalDate.now())));
        assertThat(getJson(url(gl) + "/gl/IFRS_BS_PNL").get("balanced").asBoolean()).isTrue();
        assertBooked(
                bookDirect(
                        "D",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_B",
                        "{\"PRINCIPAL\":100}",
                        TRADE_DAY));
        String freeze = api("snapshots?pko=LOCAL_GAAP_PKO&asOf=" + TRADE_DAY);
        var id = post(freeze, "{}");
        assertBooked(id);
        assertThat(post(freeze, "{}").body()).isEqualTo(id.body());
        assertThat(getJson(api("snapshots?id=" + id.body()))).isNotEmpty();
        assertRejected(
                bookDirect(
                        "D2", "DEPOSIT", "BOOKED", "ACC_CLIENT_B", "{\"PRINCIPAL\":1}", TRADE_DAY),
                "frozen");
        assertThat(accountingRows("SELECT count(*) FROM booking_tx WHERE ref_id='D2'")).isZero();
        assertThat(getJson(api("events?refId=D2"))).isEmpty();
        assertBooked(
                bookDirect(
                        "D2",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_B",
                        "{\"PRINCIPAL\":1}",
                        SETTLEMENT_DAY));
        assertThat(positions("LOCAL_GAAP_PKO", SETTLEMENT_DAY))
                .containsEntry("POS_LGAAP_CLI_B", "-101.00/-101.00");
        var turnover =
                getJson(
                        api(
                                "turnover?pko=IFRS_PKO&posId=POS_IFRS_CLI_B&from="
                                        + SETTLEMENT_DAY
                                        + "&to="
                                        + SETTLEMENT_DAY));
        assertThat(turnover.get(0).get("opening").decimalValue()).isEqualByComparingTo("-100");
        assertThat(turnover.get(0).get("credit").decimalValue()).isEqualByComparingTo("1");
    }

    @Test
    void concurrencyRuleFreezeRebookAndRollback() throws Exception {
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks =
                    new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
            for (int i = 0; i < 8; i++) {
                tasks.add(
                        pool.submit(
                                () ->
                                        bookDirect(
                                                "CON",
                                                "WIRE_OUT",
                                                "TEMP_BOOKED",
                                                "ACC_CLIENT_A",
                                                WIRE_AMOUNTS)));
            }
            int posted = 0;
            for (var task : tasks) {
                var result = task.get(20, java.util.concurrent.TimeUnit.SECONDS);
                assertBooked(result);
                if (!JSON.readTree(result.body()).get("postedTxIdsByPko").isEmpty()) posted++;
            }
            assertThat(posted).isOne();
        }
        try (var c = pg.getDatabase("postgres", "accounting").getConnection();
                var s = c.createStatement()) {
            s.execute(
                    "DELETE FROM pko_routing WHERE biz_type='WIRE_OUT' AND event_status='BOOKED'");
        }
        assertBooked(bookDirect("CON", "WIRE_OUT", "BOOKED", "ACC_CLIENT_A", WIRE_AMOUNTS));
        assertThat(getJson(url(accounting) + "/bookings?refId=CON")).hasSize(20);
        String correction =
                """
                {"refId":"CON","component":"FEE","targetRole":"TAX_PAYABLE",
                 "maker":"A","checker":"B","reason":"reclassify fee"}
                """;
        String endpoint = url(accounting) + "/bookings/rebook";
        assertBooked(post(endpoint, correction));
        assertThat(accountingRows("SELECT count(*) FROM position_rebook")).isZero();
        assertRejected(
                post(endpoint + "?preview=false", correction.replace("\"B\"", "\"A\"")),
                "Separate maker");
        assertBooked(post(endpoint + "?preview=false", correction));
        assertThat(accountingRows("SELECT count(*) FROM position_rebook")).isEqualTo(3);
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("POS_IFRS_FEE", "0.00/0.00")
                .containsEntry("IFRS_PKO/ACC_TAX/USD", "-15.00/-15.00");
        assertBooked(bookDirect("CON", "WIRE_OUT", "REVERSED", "ACC_CLIENT_A", "{}"));
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("IFRS_PKO/ACC_TAX/USD", "0.00/0.00");
        assertThat(getJson(api("reconciliation?pko=IFRS_PKO"))).isEmpty();
        assertThat(getJson(api("reconciliation?pko=LOCAL_GAAP_PKO"))).isEmpty();
    }

    @Test
    void ownershipPrecisionAndCumulativeLimits() throws Exception {
        String bad =
                """
                {"refId":"OWN","bizType":"SEC_BUY","eventStatus":"TEMP_BOOKED","clientAccountId":"ACC_CLIENT_C",
                 "depotId":"DEP_CLIENT_B","assetId":"US0378331005","amounts":{"PRINCIPAL":10,"QUANTITY":0.00000001}}
                """;
        assertRejected(post(url(accounting) + "/bookings", bad), "not a client depot");
        assertThat(accountingRows("SELECT count(*) FROM position WHERE asset_kind='SECURITY'"))
                .isZero();
        assertBooked(
                post(url(accounting) + "/bookings", bad.replace("DEP_CLIENT_B", "DEP_CLIENT_C")));
        assertRejected(
                bookDirect("OD", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":1.001}"),
                "precision");
        assertBooked(
                bookDirect(
                        "OD",
                        "DEPOSIT",
                        "BOOKED",
                        "ACC_CLIENT_A",
                        "{\"PRINCIPAL\":99999999999999999.99}"));
        assertRejected(
                bookDirect("OVER", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":1}"),
                "out of range");
        assertThat(accountingRows("SELECT count(*) FROM booking_event WHERE ref_id='OVER'"))
                .isZero();
    }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    private @interface LegacyDatabase {}

    @Test
    @LegacyDatabase
    void referenceSchemaBuildsOnEmptyDatabases() throws Exception {
        String ddl = java.nio.file.Files.readString(java.nio.file.Path.of("../db/schema.sql"));
        String[] sections = ddl.split("(?m)^\\\\connect (?:accounting|gl)\\s*$");
        assertThat(sections).hasSize(3);
        accountingExec(sections[1]);
        glExec(sections[2]);
        assertThat(accountingRows("SELECT count(*) FROM active_posting")).isZero();
    }

    @Test
    @LegacyDatabase
    void upgradesV6TradePreservingGenerationAndCanSettle() throws Exception {
        org.flywaydb.core.Flyway.configure()
                .dataSource(pg.getDatabase("postgres", "accounting"))
                .locations("classpath:db/accounting")
                .target("6")
                .load()
                .migrate();
        org.flywaydb.core.Flyway.configure()
                .dataSource(pg.getDatabase("postgres", "gl"))
                .locations("classpath:db/gl")
                .target("4")
                .load()
                .migrate();
        accountingExec(
                """
                INSERT INTO booking_event(ref_id,event_status,generation,biz_type,client_account_id)
                VALUES('OLD6','TEMP_BOOKED',1,'WIRE_OUT','ACC_CLIENT_A')
                """,
                "INSERT INTO booking_event_amount VALUES(1,'PRINCIPAL',100)",
                "INSERT INTO booking_batch(ref_id,pko_code,event_status,generation)"
                    + " VALUES('OLD6','IFRS_PKO','TEMP_BOOKED',1)",
                """
                INSERT INTO booking_tx(ref_id,pko_code,event_status,generation,pos_id,book_kind,booking_date,contractual_delta,actual_delta)
                SELECT 'OLD6','IFRS_PKO','TEMP_BOOKED',1,pos,kind,'2025-01-01',amount,0 FROM
                (VALUES ('POS_IFRS_NET','PRINCIPAL',100),('POS_IFRS_NET','TOTAL',-100),
                    ('POS_IFRS_CLI_A','TOTAL',100),('POS_IFRS_SUSP','PRINCIPAL',-100)) x(pos,kind,amount)
                """,
                "UPDATE position p SET contractual_balance=(SELECT"
                    + " coalesce(sum(contractual_delta),0) FROM booking_tx WHERE pos_id=p.pos_id)");
        accounting =
                boot(
                        AccountingApplication.class,
                        AccountingApplication.CONFIG_NAME,
                        "accounting",
                        null);
        gl = boot(GlApplication.class, GlApplication.CONFIG_NAME, "gl", url(accounting));
        assertThat(getJson(api("open-items?refId=OLD6")).get(0).get("remaining").decimalValue())
                .isEqualByComparingTo("100");
        assertBooked(
                bookDirect(
                        "OLD6", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":100}"));
        assertThat(accountingRows("SELECT count(*) FROM booking_tx WHERE ref_id='OLD6'"))
                .isEqualTo(4);
        assertBooked(
                bookDirect("OLD6", "WIRE_OUT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":100}"));
        assertThat(
                        accountingRows(
                                "SELECT count(*) FROM booking_tx WHERE ref_id='OLD6' AND"
                                    + " generation<>1"))
                .isZero();
        assertThat(getJson(api("open-items?refId=OLD6"))).isEmpty();
        assertBooked(bookDirect("OLD6", "WIRE_OUT", "REVERSED", "ACC_CLIENT_A", "{}"));
        assertGl("IFRS_BS_PNL", null, IFRS_EMPTY);
        assertThat(getJson(api("reconciliation?pko=IFRS_PKO"))).isEmpty();
    }

    @LegacyDatabase
    @Test
    void upgradesLegacyDataWithoutInventingTerms() throws Exception {
        var data = pg.getDatabase("postgres", "accounting");
        var config =
                org.flywaydb.core.Flyway.configure()
                        .dataSource(data)
                        .locations("classpath:db/accounting");
        config.target("4").load().migrate();
        try (var c = data.getConnection();
                var s = c.createStatement()) {
            s.execute(
                    "INSERT INTO booking_batch(ref_id,pko_code,event_status)"
                            + " VALUES('OLD','IFRS_PKO','BOOKED')");
            s.execute(
                    """
                    INSERT INTO booking_tx(ref_id,pko_code,event_status,pos_id,book_kind,booking_date,contractual_delta,actual_delta)
                    VALUES ('OLD','IFRS_PKO','BOOKED','POS_IFRS_BANK','PRINCIPAL','2025-01-01',20,20),
                           ('OLD','IFRS_PKO','BOOKED','POS_IFRS_CLI_A','PRINCIPAL','2025-01-01',-20,-20)
                    """);
            s.execute(
                    """
                    UPDATE position SET contractual_balance=t.contractual_delta,actual_balance=t.actual_delta
                    FROM booking_tx t WHERE position.pos_id=t.pos_id
                    """);
        }
        accounting =
                boot(
                        AccountingApplication.class,
                        AccountingApplication.CONFIG_NAME,
                        "accounting",
                        null);
        assertThat(accountingRows("SELECT count(*) FROM legacy_orders_for_review")).isOne();
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("POS_IFRS_BANK", "20.00/20.00");
        assertThat(getJson(api("reconciliation?pko=IFRS_PKO"))).isEmpty();
        assertRejected(
                bookDirect("OLD", "DEPOSIT", "REVERSED", "ACC_CLIENT_A", "{}"), "requires review");
        assertBooked(bookDirect("NEW", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\":1}"));
    }

    @Test
    void frozenValuationAtomicityAndFxBridge() throws Exception {
        assertBooked(
                post(
                        url(accounting) + "/bookings",
                        """
                        {"refId":"EU","eventStatus":"BOOKED","bizType":"DEPOSIT","clientAccountId":"ACC_CLIENT_A",
                         "currency":"EUR","amounts":{"PRINCIPAL":100},"bookingDate":"%s"}
                        """
                                .formatted(TRADE_DAY)));
        String snapshot = api("snapshots?pko=IFRS_PKO&asOf=" + SETTLEMENT_DAY);
        assertRejected(post(snapshot, "{}"), "Missing quote");
        assertBooked(
                post(
                        api("quotes"),
                        """
                        {"asset":"EUR","date":"%s","price":1.10,"currency":"USD","source":"fixture"}
                        """
                                .formatted(SETTLEMENT_DAY)));
        assertBooked(
                security(
                        "STOCK",
                        "SEC_BUY",
                        "TEMP_BOOKED",
                        "{\"PRINCIPAL\":10,\"QUANTITY\":1}",
                        ",\"bookingDate\":\"" + TRADE_DAY + "\""));
        assertBooked(
                security(
                        "STOCK",
                        "SEC_BUY",
                        "BOOKED",
                        "{\"PRINCIPAL\":10,\"QUANTITY\":1}",
                        ",\"bookingDate\":\"" + SETTLEMENT_DAY + "\""));
        var id = post(snapshot, "{}");
        assertBooked(id);
        String path = api("valuations?id=" + id.body());
        assertRejected(post(path, "{}"), "Missing quote");
        assertThat(getJson(path)).isEmpty();
        for (LocalDate date : new LocalDate[] {TRADE_DAY, SETTLEMENT_DAY}) {
            assertBooked(
                    post(
                            api("quotes"),
                            """
                            {"asset":"EUR","date":"%s","price":%s,"currency":"USD","source":"fixture"}
                            """
                                    .formatted(date, date.equals(TRADE_DAY) ? "1.05" : "1.10")));
        }
        assertBooked(
                post(
                        api("quotes"),
                        """
                        {"asset":"US0378331005","date":"%s","price":10,"currency":"USD","source":"fixture"}
                        """
                                .formatted(SETTLEMENT_DAY)));
        assertBooked(post(path, "{}"));
        assertBooked(post(path, "{}"));
        assertThat(getJson(path)).hasSize(6);
        var bridge =
                getJson(
                        api(
                                "revaluation?posId=IFRS_PKO/ACC_BANK_CASH/EUR&from="
                                        + TRADE_DAY
                                        + "&to="
                                        + SETTLEMENT_DAY));
        assertThat(bridge.get("fxEffectUsd").decimalValue()).isEqualByComparingTo("5.00");
        assertThat(bridge.get("closingUsd").decimalValue()).isEqualByComparingTo("110.00");
    }

    private static boolean scheduled;
    private static boolean secure;

    @Test
    void orderVersionsPositionStateAndReplacement() throws Exception {
        String wire =
                """
                {"refId":"ORD","eventId":"e1","eventVersion":1,"bizType":"WIRE_OUT","eventStatus":"TEMP_BOOKED",
                 "clientAccountId":"ACC_CLIENT_A","amounts":{"PRINCIPAL":100},"tradeDate":"%s","valueDate":"%s"}
                """
                        .formatted(TRADE_DAY, SETTLEMENT_DAY);
        String endpoint = url(accounting) + "/bookings";
        assertBooked(post(endpoint, wire));
        String settle = wire.replace("TEMP_BOOKED", "BOOKED").replace("e1", "e2");
        assertRejected(post(endpoint, settle), "version");
        String freeze =
                """
                {"posId":"POS_IFRS_CLI_A","version":1,"state":"FROZEN","reason":"review"}
                """;
        assertBooked(post(api("state"), freeze));
        String next = settle.replace("Version\":1", "Version\":2");
        assertRejected(post(endpoint, next), "inactive");
        assertBooked(post(api("state"), freeze.replace("FROZEN", "ACTIVE").replace(":1,", ":2,")));
        assertBooked(post(endpoint, next));
        assertBooked(post(endpoint, next));
        assertThat(getJson(api("events?refId=ORD"))).hasSize(14);
        String replace =
                """
                {"reversal":{"refId":"ORD","eventId":"e3","eventVersion":3,"bizType":"WIRE_OUT",
                  "eventStatus":"REVERSED","clientAccountId":"ACC_CLIENT_A","amounts":{}},
                 "replacement":{"refId":"NEW","eventId":"new1","bizType":"WIRE_OUT","eventStatus":"TEMP_BOOKED",
                  "clientAccountId":"ACC_CLIENT_A","amounts":{"PRINCIPAL":90}},"reason":"correction"}
                """;
        assertRejected(post(endpoint + "/replace", replace.replace(":90", ":0")), "positive");
        assertThat(
                        accountingRows(
                                "SELECT count(*) FROM booking_event WHERE event_status='REVERSED'"))
                .isZero();
        assertBooked(post(endpoint + "/replace", replace));
        assertBooked(post(endpoint + "/replace", replace));
        assertThat(getJson(api("open-items?refId=NEW")).get(0).get("remaining").decimalValue())
                .isEqualByComparingTo("90");
        assertThat(getJson(api("reconciliation?pko=IFRS_PKO"))).isEmpty();
    }

    @Test
    void controlRulesAndTerminalPosition() throws Exception {
        try (var c = pg.getDatabase("postgres", "accounting").getConnection();
                var s = c.createStatement()) {
            assertThatThrownBy(() -> s.execute("UPDATE primary_template SET side='CR'"))
                    .isInstanceOf(SQLException.class);
            assertThatThrownBy(
                            () ->
                                    s.execute(
                                            "UPDATE counterpart_rule SET side='CR' WHERE"
                                                    + " book_kind='PRINCIPAL'"))
                    .isInstanceOf(SQLException.class);
            s.execute(
                    "UPDATE counterpart_rule SET target_role='TAX_PAYABLE' WHERE book_kind='FEE'");
        }
        assertBooked(bookDirect("F", "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS));
        assertThat(positions("IFRS_PKO", LocalDate.now()))
                .containsEntry("IFRS_PKO/ACC_TAX/USD", "-15.00/0.00");
        String open =
                """
                {"pko":"IFRS_PKO","accountId":"ACC_CLIENT_A","asset":"EUR","reason":"setup"}
                """;
        var response = post(api("open"), open);
        assertBooked(response);
        String state =
                """
                {"posId":"IFRS_PKO/ACC_CLIENT_A/EUR","state":"INACTIVE","version":0,"reason":"disable"}
                """;
        assertBooked(post(api("state"), state));
        assertBooked(post(api("state"), state.replace("INACTIVE", "CLOSED").replace(":0,", ":1,")));
        assertRejected(
                post(api("state"), state.replace("INACTIVE", "ACTIVE").replace(":0,", ":2,")),
                "transition");
        assertRejected(post(api("open"), open), "existing");
    }

    private static final String MAKER = java.util.UUID.randomUUID().toString();
    private static final String CHECKER = java.util.UUID.randomUUID().toString();
    private static final String OTHER = java.util.UUID.randomUUID().toString();
    private static final String WRITER = java.util.UUID.randomUUID().toString();
    private static final String CONFIG =
            "BANK/RETAIL:maker:CONTROL:"
                    + MAKER
                    + ";BANK/RETAIL:checker:CONTROL:"
                    + CHECKER
                    + ";BANK/RETAIL:writer:WRITE:"
                    + WRITER
                    + ";EAST/PRIVATE:other:CONTROL:"
                    + OTHER;

    private static HttpResponse<String> call(String uri, String token, String scope, String json)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(uri))
                        .header("X-Book-Scope", scope)
                        .header("Authorization", "Bearer " + token);
        if (json != null)
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    private @interface Secured {}

    @Test
    @Secured
    void isolatedBooksAndControlledClose() throws Exception {
        String home = "BANK/RETAIL", other = "EAST/PRIVATE";
        String book = url(accounting) + "/bookings";
        String deposit =
                """
                {"refId":"D","bizType":"DEPOSIT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A",
                 "amounts":{"PRINCIPAL":100}}
                """;
        assertThat(get(api("books")).statusCode()).isEqualTo(401);
        assertThat(call(book, WRITER, other, deposit).statusCode()).isEqualTo(403);
        assertBooked(call(book, WRITER, home, deposit));
        assertBooked(call(book, OTHER, other, deposit.replace(":100", ":250")));
        assertThat(call(book, WRITER, home, deposit.replace("BOOKED", "REVERSED")).statusCode())
                .isEqualTo(403);
        String glUrl = url(gl) + "/gl/IFRS_BS_PNL";
        var east = call(glUrl, OTHER, other, null);
        assertBooked(east);
        assertThat(JSON.readTree(east.body()).get("assets").decimalValue())
                .isEqualByComparingTo("250");
        assertThat(
                        JSON.readTree(call(glUrl, MAKER, home, null).body())
                                .get("assets")
                                .decimalValue())
                .isEqualByComparingTo("100");
        assertBooked(
                call(
                        book,
                        MAKER,
                        home,
                        """
                        {"refId":"FX","bizType":"FX_SPOT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A",
                         "currency":"USD","counterCurrency":"EUR","amounts":{"PRINCIPAL":110,"COUNTER":100}}
                        """));
        assertBooked(
                call(
                        api("quotes"),
                        MAKER,
                        home,
                        """
                        {"asset":"EUR","date":"%s","currency":"USD","price":1.20,"source":"test"}
                        """
                                .formatted(LocalDate.now())));
        String statement =
                """
                {"pko":"IFRS_PKO","date":"%s","source":"test","balances":{"POS_IFRS_BANK":100}}
                """
                        .formatted(LocalDate.now());
        var mismatch = call(api("statements"), MAKER, home, statement.replace(":100", ":99"));
        assertBooked(mismatch);
        assertRejected(call(api("close?runId=1"), MAKER, home, "{}"), "clean");
        assertBooked(call(api("statements"), MAKER, home, statement));
        var close = call(api("close?runId=2"), MAKER, home, "{}");
        assertBooked(close);
        assertThat(JSON.readTree(close.body()).get("actualFx").decimalValue())
                .isEqualByComparingTo("10");
        assertBooked(call(api("close?runId=2"), MAKER, home, "{}"));
        assertThat(accountingRows("SELECT count(*) FROM fx_adjustment")).isOne();
        assertThat(JSON.readTree(call(glUrl, MAKER, home, null).body()).get("balanced").asBoolean())
                .isTrue();
        String publication = glUrl + "/publications";
        var frozen = call(publication + "?asOf=" + LocalDate.now(), MAKER, home, "{}");
        assertBooked(frozen);
        assertThat(JSON.readTree(frozen.body()).get("snapshotId").asLong()).isOne();
        var request =
                call(api("reopen-requests"), MAKER, home, "{\"snapshotId\":1,\"reason\":\"test\"}");
        assertBooked(request);
        String approve = api("reopen?requestId=" + request.body());
        assertRejected(call(approve, MAKER, home, "{}"), "Independent");
        assertBooked(call(approve, CHECKER, home, "{}"));
        assertThat(accountingRows("SELECT count(*) FROM booking_tx WHERE storno_of IS NOT NULL"))
                .isEqualTo(2);
        assertThat(accountingRows("SELECT count(*) FROM position_pillar WHERE snapshot_id=1"))
                .isPositive();
        assertThat(call(publication + "?asOf=" + LocalDate.now(), MAKER, home, "{}").statusCode())
                .isEqualTo(409);
        assertThat(call(publication + "/1", MAKER, home, null).body()).isEqualTo(frozen.body());
        assertBooked(call(api("statements"), MAKER, home, statement));
        assertBooked(call(api("close?runId=3"), MAKER, home, "{}"));
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='IFRS_PKO/ACC_FX_PNL/USD'"))
                .isEqualTo(10);
    }

    @Test
    void calculatesFeeAndReplaysIncrementalPillar() throws Exception {
        String quote =
                url(accounting)
                        + "/bookings/fee?schedule=BUY_USD_1&bizType=SEC_BUY&currency=USD&principal=10000&tradeDate="
                        + TRADE_DAY;
        assertThat(getJson(quote).get("fee").decimalValue()).isEqualByComparingTo("15");
        String schedule = ",\"feeSchedule\":\"BUY_USD_1\",\"bookingDate\":\"" + TRADE_DAY + "\"";
        String amounts = "{\"PRINCIPAL\":10000,\"QUANTITY\":100}";
        String agreed = "{\"PRINCIPAL\":10000,\"QUANTITY\":100,\"FEE\":15}";
        assertRejected(
                security("P", "SEC_BUY", "TEMP_BOOKED", agreed.replace(":15", ":12"), schedule),
                "Fee differs");
        assertBooked(security("P", "SEC_BUY", "TEMP_BOOKED", amounts, schedule));
        assertBooked(security("P", "SEC_BUY", "TEMP_BOOKED", amounts, schedule));
        String freeze = api("snapshots?pko=IFRS_PKO&asOf=");
        assertBooked(post(freeze + TRADE_DAY, "{}"));
        assertBooked(
                security(
                        "P",
                        "SEC_BUY",
                        "BOOKED",
                        agreed,
                        ",\"bookingDate\":\"" + SETTLEMENT_DAY + "\""));
        assertBooked(post(freeze + SETTLEMENT_DAY, "{}"));
        assertThat(getJson(api("snapshots/verify?id=2"))).isEmpty();
        assertThat(positions("IFRS_PKO", SETTLEMENT_DAY))
                .containsEntry("POS_IFRS_CLI_C", "10015.00/10015.00");
        try (var c = pg.getDatabase("postgres", "gl").getConnection();
                var s = c.createStatement()) {
            s.execute("UPDATE balacc SET parent_id='1000' WHERE balacc_id='1000'");
        }
        assertThat(get(url(gl) + "/gl/IFRS_BS_PNL").statusCode()).isEqualTo(422);
    }

    @Test
    @Secured
    void rebookRequiresMatchingApprovalAndFailedCloseLeavesNoAdjustment() throws Exception {
        String home = "BANK/RETAIL";
        String book = url(accounting) + "/bookings";
        String wire =
                """
                {"refId":"W","bizType":"WIRE_OUT","eventStatus":"TEMP_BOOKED","clientAccountId":"ACC_CLIENT_A",
                 "amounts":{"PRINCIPAL":100,"FEE":10}}
                """;
        assertBooked(call(book, WRITER, home, wire));
        assertBooked(call(book, WRITER, home, wire.replace("TEMP_BOOKED", "BOOKED")));
        String correction =
                """
                {"refId":"W","component":"FEE","targetRole":"TAX_PAYABLE","reason":"test",
                 "maker":"maker","checker":"checker"}
                """;
        String apply = book + "/rebook?preview=false";
        assertRejected(call(apply, CHECKER, home, correction), "Independent");
        assertBooked(call(book + "/rebook", MAKER, home, correction));
        assertRejected(call(apply, MAKER, home, correction), "identity");
        assertBooked(call(apply, CHECKER, home, correction));
        String securedBuy =
                """
                {"refId":"B","bizType":"SEC_BUY","eventStatus":"TEMP_BOOKED","clientAccountId":"ACC_CLIENT_A",
                 "assetId":"US0378331005","depotId":"DEP_CLIENT_A","amounts":{"PRINCIPAL":10,"QUANTITY":1}}
                """;
        assertBooked(call(book, WRITER, home, securedBuy));
        assertBooked(call(book, WRITER, home, securedBuy.replace("TEMP_BOOKED", "BOOKED")));
        assertBooked(
                call(
                        book,
                        WRITER,
                        home,
                        """
                        {"refId":"F","bizType":"FX_SPOT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A",
                         "currency":"USD","counterCurrency":"EUR","amounts":{"PRINCIPAL":110,"COUNTER":100}}
                        """));
        assertBooked(
                call(
                        api("quotes"),
                        MAKER,
                        home,
                        """
                        {"asset":"EUR","date":"%s","currency":"USD","price":1.2,"source":"test"}
                        """
                                .formatted(LocalDate.now())));
        String statement =
                """
                {"pko":"IFRS_PKO","date":"%s","source":"test",
                "balances":{"POS_IFRS_BANK":-110,"IFRS_PKO/DEP_CUSTODIAN/US0378331005":1}}
                """
                        .formatted(LocalDate.now());
        assertBooked(call(api("statements"), MAKER, home, statement));
        assertRejected(call(api("close?runId=1"), MAKER, home, "{}"), "Missing quote");
        assertThat(
                        accountingRows(
                                "SELECT count(*) FROM booking_event WHERE"
                                        + " biz_type='FX_REVALUATION'"))
                .isZero();
        assertThat(accountingRows("SELECT count(*) FROM position_snapshot")).isZero();
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='IFRS_PKO/ACC_FX_PNL/USD'"))
                .isZero();
        assertBooked(
                call(
                        api("quotes"),
                        MAKER,
                        home,
                        """
                        {"asset":"US0378331005","date":"%s","currency":"USD","price":12,"source":"test"}
                        """
                                .formatted(LocalDate.now())));
        assertBooked(call(api("close?runId=1"), MAKER, home, "{}"));
        assertThat(accountingRows("SELECT count(*) FROM fx_adjustment")).isOne();
    }

    private static long statement(String day, int cash) throws Exception {
        var run =
                post(
                        api("statements"),
                        """
                        {"pko":"IFRS_PKO","date":"%s","source":"bank","balances":{"POS_IFRS_BANK":%d}}
                        """
                                .formatted(day, cash));
        assertBooked(run);
        assertThat(JSON.readTree(run.body()).get("differences")).isEmpty();
        return JSON.readTree(run.body()).get("id").asLong();
    }

    @Test
    void leapYearValueDateAndLateBookings() throws Exception {
        String deposit =
                """
                {"refId":"D","bizType":"DEPOSIT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A",
                "amounts":{"PRINCIPAL":36600},"bookingDate":"2024-02-26","valueDate":"2024-02-28"}
                """;
        assertBooked(post(url(accounting) + "/bookings", deposit));
        String interest =
                """
                {"planId":"i","posId":"POS_IFRS_CLI_A","kind":"INTEREST","starts":"2024-02-26",
                 "ends":"2024-03-01","annualRate":0.1,"basis":"ACT_ACT"}
                """;
        assertBooked(post(api("plans"), interest));
        assertRejected(post(api("plans"), interest.replace("\"i\"", "\"i2\"")), "Overlapping");
        var close = api("close?runId=" + statement("2024-02-29", 36600));
        assertBooked(post(close, "{}"));
        assertBooked(post(close, "{}"));
        assertThat(positions("IFRS_PKO", LocalDate.parse("2024-02-29")))
                .containsEntry("POS_IFRS_CLI_A", "-36620.00/-36620.00")
                .containsEntry("IFRS_PKO/ACC_INTEREST/USD", "20.00/20.00");
        assertRejected(
                post(
                        url(accounting) + "/bookings",
                        deposit.replace("\"D\"", "\"D2\"").replace("2024-02-26", "2024-03-01")),
                "settled interest");
        assertBooked(post(api("close?runId=" + statement("2024-03-01", 36600)), "{}"));
        assertThat(positions("IFRS_PKO", LocalDate.parse("2024-03-01")))
                .containsEntry("POS_IFRS_CLI_A", "-36630.00/-36630.00");
        assertThat(getJson(api("snapshots/verify?id=2"))).isEmpty();
    }

    @Test
    void recurringAndDeferredChargesRetryWithoutDuplicateDebits() throws Exception {
        LocalDate first = LocalDate.parse("2024-08-30");
        for (String status : List.of("TEMP_BOOKED", "BOOKED"))
            assertBooked(
                    bookDirect(
                            "W", "WIRE_OUT", status, "ACC_CLIENT_A", "{\"PRINCIPAL\":100}", first));
        String deferred =
                """
                {"planId":"late","posId":"POS_IFRS_CLI_A","kind":"DEFERRED","fee":7,"tradeRef":"W",
                 "starts":"2024-08-31","ends":"2024-08-31"}
                """;
        assertBooked(post(api("plans"), deferred));
        assertRejected(post(api("plans"), deferred.replace("late", "dup")), "Duplicate");
        String recurring =
                """
                {"planId":"m","posId":"POS_IFRS_CLI_A","kind":"PERIODIC","fee":5,"intervalMonths":1,
                 "starts":"2024-08-31","ends":"2024-11-30"}
                """;
        assertBooked(post(api("plans"), recurring));
        try (var c = pg.getDatabase("postgres", "accounting").getConnection();
                var s = c.createStatement()) {
            s.execute("INSERT INTO non_business_day VALUES ('2024-09-02','fixture')");
        }
        assertBooked(post(api("close?runId=" + statement("2024-09-02", -100)), "{}"));
        assertThat(getJson(api("period-postings?snapshotId=1"))).isEmpty();
        long id = statement("2024-09-03", -100);
        String job = api("close-jobs?runId=" + id);
        String execute = api("close-jobs/execute?runId=" + id);
        assertBooked(post(job, "{}"));
        String freeze =
                """
                {"posId":"POS_IFRS_FEE","state":"FROZEN","version":0,"reason":"test"}
                """;
        assertBooked(post(api("state"), freeze));
        assertRejected(post(execute, "{}"), "inactive");
        assertThat(getJson(job).get("status").asString()).isEqualTo("FAILED");
        assertThat(accountingRows("SELECT count(*) FROM booking_event WHERE event_status='POSTED'"))
                .isZero();
        assertBooked(post(api("state"), freeze.replace("FROZEN", "ACTIVE").replace(":0,", ":1,")));
        assertBooked(post(job, "{}"));
        assertBooked(post(execute, "{}"));
        assertBooked(post(execute, "{}"));
        assertThat(getJson(job).get("attempts").asInt()).isEqualTo(2);
        assertThat(positions("IFRS_PKO", LocalDate.parse("2024-09-03")))
                .containsEntry("POS_IFRS_FEE", "-12.00/-12.00");
        assertRejected(
                bookDirect("W", "WIRE_OUT", "REVERSED", "ACC_CLIENT_A", "{}"), "deferred charge");
        assertBooked(
                post(
                        api("plans/cancel"),
                        """
                        {"planId":"m","effective":"2024-10-01","reason":"end of service"}
                        """));
        assertBooked(post(api("close?runId=" + statement("2024-11-30", -100)), "{}"));
        assertThat(positions("IFRS_PKO", LocalDate.parse("2024-11-30")))
                .containsEntry("POS_IFRS_FEE", "-17.00/-17.00");
    }

    @Test
    @Secured
    void yearEndClosesIncomeAndReopenRestoresBalances() throws Exception {
        String home = "BANK/RETAIL";
        String deposit =
                """
                {"refId":"Y","bizType":"DEPOSIT","eventStatus":"BOOKED","clientAccountId":"ACC_CLIENT_A",
                 "amounts":{"PRINCIPAL":1000},"bookingDate":"2024-12-30"}
                """;
        assertBooked(call(url(accounting) + "/bookings", WRITER, home, deposit));
        assertBooked(
                call(
                        api("plans"),
                        MAKER,
                        home,
                        """
                        {"planId":"Y1","posId":"POS_IFRS_CLI_A","kind":"PERIODIC","fee":15,"intervalMonths":12,
                         "starts":"2024-12-31","ends":"2024-12-31"}
                        """));
        String statement =
                """
                {"pko":"IFRS_PKO","date":"2024-12-31","source":"bank","balances":{"POS_IFRS_BANK":1000}}
                """;
        assertBooked(call(api("statements"), MAKER, home, statement));
        assertBooked(call(api("close?runId=1"), MAKER, home, "{}"));
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE pos_id='POS_IFRS_FEE'"))
                .isZero();
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='IFRS_PKO/ACC_RETAINED/USD'"))
                .isEqualTo(-15);
        var glReport = call(url(gl) + "/gl/IFRS_BS_PNL?asOf=2024-12-31", MAKER, home, null);
        assertBooked(glReport);
        assertThat(JSON.readTree(glReport.body()).get("balanced").asBoolean()).isTrue();
        assertBooked(
                call(
                        api("reopen-requests"),
                        MAKER,
                        home,
                        "{\"snapshotId\":1,\"reason\":\"test\"}"));
        assertBooked(call(api("reopen?requestId=1"), CHECKER, home, "{}"));
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='POS_IFRS_CLI_A'"))
                .isEqualTo(-1000);
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='IFRS_PKO/ACC_RETAINED/USD'"))
                .isZero();
        assertBooked(call(api("statements"), MAKER, home, statement));
        assertBooked(call(api("close?runId=2"), MAKER, home, "{}"));
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='POS_IFRS_CLI_A'"))
                .isEqualTo(-985);
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='IFRS_PKO/ACC_RETAINED/USD'"))
                .isEqualTo(-15);
    }

    @Test
    void matchesExternalDetailsAndDetectsChangesBeforeClose() throws Exception {
        LocalDate day = LocalDate.parse("2024-03-01");
        String amount = "{\"PRINCIPAL\":100}";
        assertBooked(bookDirect("S1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", amount, day));
        long txId = accountingRows("SELECT tx_id FROM booking_tx WHERE pos_id='POS_IFRS_BANK'");
        String detail =
                """
                {"pko":"IFRS_PKO","source":"bank","date":"2024-03-01","balances":{"POS_IFRS_BANK":100},
                 "lines":[
                 {"txId":%d,"lineId":"x","posId":"POS_IFRS_BANK","asset":"USD","movement":40,"valueDate":"2024-03-01"},
                 {"txId":%d,"lineId":"y","posId":"POS_IFRS_BANK","asset":"USD","movement":60,"valueDate":"2024-03-01"}]}
                """
                        .formatted(txId, txId);
        var wrong = post(api("statements"), detail.replace(":40,", ":39,"));
        assertBooked(wrong);
        assertThat(JSON.readTree(wrong.body()).get("differences")).isEmpty();
        assertThat(JSON.readTree(wrong.body()).get("issues").get(0).get("problem").asString())
                .isEqualTo("AMOUNT");
        assertRejected(post(api("close?runId=1"), "{}"), "clean");
        assertRejected(
                post(api("statements"), detail.substring(0, detail.indexOf(",\n")) + "}"),
                "Detailed");
        String action = "{\"caseId\":1,\"owner\":\"ops\",\"note\":\"review\"}";
        assertBooked(post(api("cases/assign"), action));
        assertThat(getJson(api("cases?runId=1")).get(0).get("owner_name").asString())
                .isEqualTo("ops");
        assertRejected(post(api("statements"), detail.replace("\"y\"", "\"x\"")), "Duplicate");
        var clean = post(api("statements"), detail);
        assertBooked(clean);
        assertThat(JSON.readTree(clean.body()).get("issues")).isEmpty();
        assertRejected(post(api("cases/assign"), action), "Open case");
        long id = JSON.readTree(clean.body()).get("id").asLong();
        assertBooked(bookDirect("S2", "DEPOSIT", "BOOKED", "ACC_CLIENT_B", amount, day));
        assertBooked(bookDirect("S2", "DEPOSIT", "REVERSED", "ACC_CLIENT_B", "{}", day));
        assertRejected(post(api("close?runId=" + id), "{}"), "detail changed");
        assertThat(accountingRows("SELECT count(*) FROM period_close")).isZero();
    }

    @Test
    @Secured
    void scheduledCloseIsScopedAndCannotSkipYearEnd() throws Exception {
        String home = "BANK/RETAIL", other = "EAST/PRIVATE";
        String rule =
                """
                {"planId":"x","posId":"POS_IFRS_CLI_A","kind":"PERIODIC","fee":8,"intervalMonths":1,
                  "starts":"2024-12-30","ends":"2024-12-30"}
                """;
        assertBooked(call(api("plans"), MAKER, home, rule));
        String statement =
                """
                {"pko":"IFRS_PKO","date":"2024-12-31","source":"fixture","balances":{}}
                """;
        assertBooked(
                call(
                        api("statements"),
                        MAKER,
                        home,
                        statement.replace("2024-12-31", "2025-01-02")));
        assertRejected(call(api("close?runId=1"), MAKER, home, "{}"), "year end");
        assertBooked(call(api("statements"), MAKER, home, statement));
        assertBooked(call(api("statements"), OTHER, other, statement));
        assertBooked(call(api("close-jobs?runId=2"), MAKER, home, "{}"));
        assertBooked(call(api("close-jobs?runId=1"), OTHER, other, "{}"));
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < until) {
            if (accountingRows("SELECT count(*) FROM period_close") == 1
                    && accountingRows("SELECT count(*) FROM book_east_private.period_close") == 1)
                break;
            Thread.sleep(100);
        }
        assertThat(accountingRows("SELECT count(*) FROM period_close WHERE actor='scheduler'"))
                .isOne();
        assertThat(
                        accountingRows(
                                "SELECT count(*) FROM book_east_private.period_close WHERE"
                                        + " actor='scheduler'"))
                .isOne();
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM position WHERE"
                                        + " pos_id='POS_IFRS_CLI_A'"))
                .isEqualTo(8);
        assertThat(
                        accountingRows(
                                "SELECT actual_balance FROM book_east_private.position WHERE"
                                        + " pos_id='POS_IFRS_CLI_A'"))
                .isZero();
    }

    private static HttpResponse<String> bookDirect(
            String refId,
            String bizType,
            String eventStatus,
            String clientAccountId,
            String amounts)
            throws Exception {
        return bookDirect(refId, bizType, eventStatus, clientAccountId, amounts, null);
    }

    private static HttpResponse<String> bookDirect(
            String refId,
            String bizType,
            String eventStatus,
            String clientAccountId,
            String amounts,
            LocalDate bookingDate)
            throws Exception {
        return post(
                url(accounting) + "/bookings",
                """
                {"refId": "%s", "bizType": %s, "eventStatus": "%s", "clientAccountId": "%s", "amounts": %s, "bookingDate": %s}"""
                        .formatted(
                                refId,
                                bizType == null ? "null" : '"' + bizType + '"',
                                eventStatus,
                                clientAccountId,
                                amounts,
                                bookingDate == null ? "null" : '"' + bookingDate.toString() + '"'));
    }

    private static HttpResponse<String> bookSecurities(
            String refId, String eventStatus, String depotId, String assetId, LocalDate bookingDate)
            throws Exception {
        return post(
                url(accounting) + "/bookings",
                """
                {"refId": "%s", "bizType": "SEC_BUY", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {"PRINCIPAL": 10000.00, "QUANTITY": 100}, "bookingDate": %s, "depotId": %s, "assetId": "%s"}"""
                        .formatted(
                                refId,
                                eventStatus,
                                bookingDate == null ? "null" : '"' + bookingDate.toString() + '"',
                                depotId == null ? "null" : '"' + depotId + '"',
                                assetId));
    }

    private static HttpResponse<String> bookInstrument(
            String refId,
            String bizType,
            String eventStatus,
            String amounts,
            String assetId,
            LocalDate bookingDate)
            throws Exception {
        return post(
                url(accounting) + "/bookings",
                """
                {"refId": "%s", "bizType": "%s", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": %s, "bookingDate": "%s", "depotId": "DEP_CLIENT_C", "assetId": %s}"""
                        .formatted(
                                refId,
                                bizType,
                                eventStatus,
                                amounts,
                                bookingDate,
                                assetId == null ? "null" : '"' + assetId + '"'));
    }

    /** posId -> "contractual/actual" as of the end of {@code asOf}. */
    private static Map<String, String> positions(String pko, LocalDate asOf) throws Exception {
        Map<String, String> byPos = new TreeMap<>();
        for (JsonNode p : getJson(url(accounting) + "/positions?pko=" + pko + "&asOf=" + asOf)) {
            byPos.put(
                    p.get("posId").asString(),
                    plain(p.get("contractualBalance")) + "/" + plain(p.get("actualBalance")));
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
                Statement s = c.createStatement();
                var rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static ConfigurableApplicationContext boot(
            Class<?> app, String configName, String db, String accountingUrl) {
        return new SpringApplicationBuilder(app)
                .run(
                        "--spring.config.name=" + configName,
                        "--book.access=" + (secure ? CONFIG : ""),
                        "--accounting.close-cron=" + (scheduled ? "*/1 * * * * *" : "-"),
                        "--server.port=0",
                        "--server.shutdown=immediate",
                        "--spring.datasource.url=" + pg.getJdbcUrl("postgres", db),
                        "--spring.datasource.username=postgres",
                        "--spring.datasource.password=",
                        "--accounting.url=" + (accountingUrl == null ? "" : accountingUrl),
                        // the test computes its dates with LocalDate.now(), so the business
                        // calendar must use the same zone
                        "--accounting.business-zone=" + java.time.ZoneId.systemDefault());
    }

    private static String url(ConfigurableApplicationContext ctx) {
        return "http://localhost:" + ctx.getEnvironment().getProperty("local.server.port");
    }

    private static void assertGl(String balstruId, LocalDate asOf, Map<String, String> expected)
            throws Exception {
        JsonNode report =
                getJson(url(gl) + "/gl/" + balstruId + (asOf == null ? "" : "?asOf=" + asOf));
        Map<String, String> actual = new TreeMap<>();
        for (JsonNode account : report.get("accounts")) {
            actual.put(account.get("balaccId").asString(), plain(account.get("amount")));
        }
        var complete = new TreeMap<>(expected);
        complete.put(balstruId.startsWith("IFRS") ? "4040" : "P400", "0.00");
        complete.put(balstruId.startsWith("IFRS") ? "4030" : "P300", "0.00");
        complete.put(balstruId.startsWith("IFRS") ? "3000" : "E000", "0.00");
        complete.put(balstruId.startsWith("IFRS") ? "3010" : "E100", "0.00");
        for (String suffix : new String[] {"310", "320", "330"}) {
            complete.put((balstruId.startsWith("IFRS") ? "2" : "L") + suffix, "0.00");
        }
        assertThat(actual).as(balstruId + " as of " + asOf).isEqualTo(complete);
        assertThat(report.get("balanced").asBoolean()).as(balstruId + " trial balance").isTrue();
        assertThat(report.get("assets").decimalValue())
                .isEqualByComparingTo(
                        new BigDecimal(
                                expected.get(balstruId.startsWith("IFRS") ? "1000" : "A000")));
    }

    private static HttpResponse<String> post(String uri, String body) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create(uri))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(String uri) throws Exception {
        return HTTP.send(
                HttpRequest.newBuilder(URI.create(uri)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
