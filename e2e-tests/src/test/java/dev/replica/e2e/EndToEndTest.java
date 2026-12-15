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

    private static final Map<String, String> IFRS_EMPTY = Map.of(
            "1000", "0.00", "1010", "0.00", "1020", "0.00", "2000", "0.00", "2010", "0.00", "2020", "0.00",
            "4000", "0.00", "4010", "0.00");
    private static final Map<String, String> IFRS_AFTER_DEPOSIT = Map.of(
            "1000", "10000.00", "1010", "10000.00", "1020", "0.00", "2000", "10000.00", "2010", "10000.00",
            "2020", "0.00", "4000", "0.00", "4010", "0.00");
    private static final Map<String, String> IFRS_TRADE_DATE = Map.of(
            "1000", "12015.00", "1010", "10000.00", "1020", "2015.00", "2000", "12000.00", "2010", "10000.00",
            "2020", "2000.00", "4000", "15.00", "4010", "15.00");
    private static final Map<String, String> IFRS_SETTLED = Map.of(
            "1000", "10015.00", "1010", "8000.00", "1020", "2015.00", "2000", "10000.00", "2010", "10000.00",
            "2020", "0.00", "4000", "15.00", "4010", "15.00");
    private static final Map<String, String> LGAAP_AFTER_DEPOSIT = Map.of(
            "A000", "10000.00", "A100", "10000.00", "A200", "0.00", "L000", "10000.00", "L100", "10000.00",
            "P000", "0.00", "P100", "0.00");
    private static final Map<String, String> LGAAP_EMPTY = Map.of(
            "A000", "0.00", "A100", "0.00", "A200", "0.00", "L000", "0.00", "L100", "0.00", "P000", "0.00", "P100", "0.00");
    private static final Map<String, String> LGAAP_SETTLED = Map.of(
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
        JsonNode cliLines = getJson(url(accounting) + "/bookings?posId=POS_IFRS_CLI_B&asOf=" + TRADE_DAY);
        assertThat(cliLines).hasSize(2);
        assertThat(cliLines.get(0).get("bookingDate").asString()).isEqualTo(TRADE_DAY.toString());
        // An owner account drills into every leaf below it.
        assertThat(getJson(url(gl) + "/gl/IFRS_BS_PNL/accounts/1000?asOf=" + TRADE_DAY).get("contributions")).hasSize(2);
        // The whole order across both PKOs: 9 IFRS + 4 Local GAAP lines, each mirrored once by the Storno.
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
        assertGl("IFRS_BS_PNL", tradeDate, Map.of(
                "1000", "10000.00", "1010", "10000.00", "1020", "0.00", "2000", "10000.00", "2010", "0.00",
                "2020", "10000.00", "4000", "0.00", "4010", "0.00"));
        assertGl("LGAAP_BS_PNL", tradeDate, LGAAP_AFTER_DEPOSIT);

        assertBooked(bookSecurities("SEC-1", "BOOKED", "DEP_CLIENT_C", ISIN, settlementDate));

        // Settlement: the cash has left the nostro; the securities are custody holdings, off the bank's balance sheet.
        assertGl("IFRS_BS_PNL", settlementDate, IFRS_EMPTY);
        assertGl("LGAAP_BS_PNL", settlementDate, LGAAP_EMPTY);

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
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "DEP_CLIENT_C", "USD", null), "is not a security id");
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "ACC_CLIENT_C", ISIN, null), "is not a client depot");
        assertRejected(bookSecurities("SEC-2", "TEMP_BOOKED", "DEP/CLIENT_C", ISIN, null), "is not a client depot");
        // Both legs are required: cash without securities (or the reverse) would give value away.
        assertRejected(post(url(accounting) + "/bookings", """
                {"refId": "SEC-2", "bizType": "SEC_BUY", "eventStatus": "TEMP_BOOKED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {"PRINCIPAL": 10000.00}, "depotId": "DEP_CLIENT_C", "assetId": "%s"}""".formatted(ISIN)),
                "requires book kind(s) [QUANTITY]");
        // Settlement must hit the depot and security of its trade date (checked on an order not yet settled).
        assertBooked(bookSecurities("SEC-4", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, deposit));
        assertRejected(bookSecurities("SEC-4", "BOOKED", "DEP_CLIENT_C", "XS0000000002", deposit), "booked CUSTODY_SECURITIES");
        assertBooked(post(url(accounting) + "/bookings", """
                {"refId": "SEC-4", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {}, "bookingDate": "%s"}""".formatted(deposit)));

        // Storno of a full buy, both PKOs, on one day before the case above: 13 lines, each mirrored once.
        LocalDate stornoDay = deposit;
        assertBooked(bookSecurities("SEC-3", "TEMP_BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(bookSecurities("SEC-3", "BOOKED", "DEP_CLIENT_C", ISIN, stornoDay));
        assertBooked(post(url(accounting) + "/bookings", """
                {"refId": "SEC-3", "bizType": "SEC_BUY", "eventStatus": "REVERSED", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {}, "bookingDate": "%s"}""".formatted(stornoDay)));
        assertThat(getJson(url(accounting) + "/bookings?refId=SEC-3")).hasSize(26);
        assertThat(positions("IFRS_PKO", stornoDay)).containsEntry("IFRS_PKO" + clientDepot, "0.00/0.00")
                .containsEntry("POS_IFRS_CLI_C", "-10000.00/-10000.00");
        assertThat(positions("LOCAL_GAAP_PKO", stornoDay)).containsEntry("LOCAL_GAAP_PKO" + custodian, "0.00/0.00");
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
                    "INSERT INTO booking_rule (pko_code, biz_type, event_status, book_kind, target_role, side, affects_contractual, affects_actual)"
                            + " VALUES ('IFRS', 'DEPOSIT', 'BOOKED', 'PRINCIPAL', 'BANK_CASH', 'DR', TRUE, TRUE)",
                    "INSERT INTO position (pos_id, account_id, pko_code, pos_type) VALUES ('POS_X', 'ACC_X', 'IFRS', 'CLIENT_CASH')",
                    "INSERT INTO booking_batch (ref_id, pko_code, event_status) VALUES ('X-1', 'IFRS', 'BOOKED')"}) {
                assertThatThrownBy(() -> s.execute(sql))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("_pko_fk");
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

    private static HttpResponse<String> bookSecurities(String refId, String eventStatus, String depotId, String assetId,
                                                       LocalDate bookingDate) throws Exception {
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": "SEC_BUY", "eventStatus": "%s", "clientAccountId": "ACC_CLIENT_C",
                 "amounts": {"PRINCIPAL": 10000.00, "QUANTITY": 100}, "bookingDate": %s, "depotId": %s, "assetId": "%s"}"""
                .formatted(refId, eventStatus, bookingDate == null ? "null" : '"' + bookingDate.toString() + '"',
                        depotId == null ? "null" : '"' + depotId + '"', assetId));
    }

    /** posId -> "contractual/actual" as of the end of {@code asOf}. */
    private static Map<String, String> positions(String pko, LocalDate asOf) throws Exception {
        Map<String, String> byPos = new TreeMap<>();
        for (JsonNode p : getJson(url(accounting) + "/positions?pko=" + pko + "&asOf=" + asOf)) {
            byPos.put(p.get("posId").asString(), p.get("contractualBalance").decimalValue().setScale(2).toPlainString()
                    + "/" + p.get("actualBalance").decimalValue().setScale(2).toPlainString());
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
            actual.put(account.get("balaccId").asString(), account.get("amount").decimalValue().setScale(2).toPlainString());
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
