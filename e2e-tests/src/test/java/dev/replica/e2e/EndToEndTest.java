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

    @Test
    void accountingRejectsBookingsThatWouldPostNothingOrTheWrongThing() throws Exception {
        // Each case must be rejected with nothing claimed: a later valid booking for the same ref still posts.
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{}"), "Nothing to book");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCPAL\": 1.00}"), "PRINCPAL");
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
