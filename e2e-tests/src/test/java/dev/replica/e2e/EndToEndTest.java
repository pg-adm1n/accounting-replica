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

    private static final Map<String, String> IFRS_EMPTY =
            Map.of(
                    "1000", "0.00", "1010", "0.00", "1020", "0.00", "2000", "0.00", "2010", "0.00",
                    "2020", "0.00", "4000", "0.00", "4010", "0.00");
    private static final Map<String, String> IFRS_AFTER_DEPOSIT =
            Map.of(
                    "1000",
                    "10000.00",
                    "1010",
                    "10000.00",
                    "1020",
                    "0.00",
                    "2000",
                    "10000.00",
                    "2010",
                    "10000.00",
                    "2020",
                    "0.00",
                    "4000",
                    "0.00",
                    "4010",
                    "0.00");
    private static final Map<String, String> IFRS_TRADE_DATE =
            Map.of(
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
            Map.of(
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
                    "2020",
                    "0.00",
                    "4000",
                    "15.00",
                    "4010",
                    "15.00");
    private static final Map<String, String> LGAAP_AFTER_DEPOSIT =
            Map.of(
                    "A000",
                    "10000.00",
                    "A100",
                    "10000.00",
                    "A200",
                    "0.00",
                    "L000",
                    "10000.00",
                    "L100",
                    "10000.00",
                    "P000",
                    "0.00",
                    "P100",
                    "0.00");
    private static final Map<String, String> LGAAP_EMPTY =
            Map.of(
                    "A000", "0.00", "A100", "0.00", "A200", "0.00", "L000", "0.00", "L100", "0.00",
                    "P000", "0.00", "P100", "0.00");
    private static final Map<String, String> LGAAP_SETTLED =
            Map.of(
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
        JsonNode cliLines =
                getJson(url(accounting) + "/bookings?posId=POS_IFRS_CLI_B&asOf=" + TRADE_DAY);
        assertThat(cliLines).hasSize(2);
        assertThat(cliLines.get(0).get("bookingDate").asString()).isEqualTo(TRADE_DAY.toString());
        // An owner account drills into every leaf below it.
        assertThat(
                        getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1000?asOf=" + TRADE_DAY)
                                .get("contributions"))
                .hasSize(2);
        // The whole order across both PKOs: 9 IFRS + 4 Local GAAP lines, each mirrored once by the
        // Storno.
        JsonNode orderLines = getJson(url(accounting) + "/bookings?refId=" + WIRE);
        assertThat(orderLines).hasSize(26);
        long mirrors = 0;
        for (JsonNode line : orderLines) {
            if (!line.get("stornoOf").isNull()) {
                mirrors++;
            }
        }
        assertThat(mirrors).isEqualTo(13);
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
        assertGl(
                "IFRS_BS_PNL",
                tradeDate,
                Map.of(
                        "1000",
                        "10000.00",
                        "1010",
                        "10000.00",
                        "1020",
                        "0.00",
                        "2000",
                        "10000.00",
                        "2010",
                        "0.00",
                        "2020",
                        "10000.00",
                        "4000",
                        "0.00",
                        "4010",
                        "0.00"));
        assertGl("LGAAP_BS_PNL", tradeDate, LGAAP_AFTER_DEPOSIT);

        assertBooked(bookSecurities("SEC-1", "BOOKED", "DEP_CLIENT_C", ISIN, settlementDate));

        // Settlement: the cash has left the nostro; the securities are custody holdings, off the
        // bank's balance sheet.
        assertGl("IFRS_BS_PNL", settlementDate, IFRS_EMPTY);
        assertGl("LGAAP_BS_PNL", settlementDate, LGAAP_EMPTY);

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
                "is not a security id");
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
                "booked CUSTODY_SECURITIES");
        assertBooked(
                post(
                        url(accounting) + "/bookings",
                        """
                        {"refId": "SEC-4", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                         "amounts": {}, "bookingDate": "%s"}"""
                                .formatted(deposit)));

        // Storno of a full buy, both PKOs, on one day before the case above: 13 lines, each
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
        assertThat(getJson(url(accounting) + "/bookings?refId=SEC-3")).hasSize(26);
        assertThat(positions("IFRS_PKO", stornoDay))
                .containsEntry("IFRS_PKO" + clientDepot, "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "-10000.00/-10000.00");
        assertThat(positions("LOCAL_GAAP_PKO", stornoDay))
                .containsEntry("LOCAL_GAAP_PKO" + custodian, "0.00/0.00");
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
                        "INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind,"
                            + " target_role, side, affects_contractual, affects_actual) VALUES"
                            + " ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL', 'BANK_CASH', 'DR', TRUE,"
                            + " TRUE)",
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
        assertThat(getJson(api("events?refId=W"))).hasSize(2);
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
        assertThat(getJson(url(accounting) + "/bookings?refId=CON")).hasSize(13);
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
        assertThat(getJson(api("events?refId=ORD"))).hasSize(7);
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

    /** posId -> "contractual/actual" as of the end of {@code asOf}. */
    private static Map<String, String> positions(String pko, LocalDate asOf) throws Exception {
        Map<String, String> byPos = new TreeMap<>();
        for (JsonNode p : getJson(url(accounting) + "/positions?pko=" + pko + "&asOf=" + asOf)) {
            byPos.put(
                    p.get("posId").asString(),
                    p.get("contractualBalance").decimalValue().setScale(2).toPlainString()
                            + "/"
                            + p.get("actualBalance").decimalValue().setScale(2).toPlainString());
        }
        return byPos;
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
            actual.put(
                    account.get("balaccId").asString(),
                    account.get("amount").decimalValue().setScale(2).toPlainString());
        }
        var complete = new TreeMap<>(expected);
        complete.put(balstruId.startsWith("IFRS") ? "4020" : "P200", "0.00");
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
