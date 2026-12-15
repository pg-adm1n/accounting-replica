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
        assertBooked(bookDirect("ORD-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 10000.00}"));
        assertBooked(bookDirect(WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS));

        // Stage 1, trade date: IFRS books the overdraft, suspense and fee; Local GAAP waits for settlement.
        Map<String, String> ifrsTradeDate = Map.of(
                "1000", "12015.00", "1010", "10000.00", "1020", "2015.00",
                "2000", "12000.00", "2010", "10000.00", "2020", "2000.00",
                "4000", "15.00", "4010", "15.00");
        assertGl("IFRS_BS_PNL", ifrsTradeDate);
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10000.00", "A100", "10000.00", "A200", "0.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "0.00", "P100", "0.00"));

        // Replaying a booking posts nothing and changes no balance.
        HttpResponse<String> replay = bookDirect(WIRE, "WIRE_OUT", "TEMP_BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        assertGl("IFRS_BS_PNL", ifrsTradeDate);

        assertBooked(bookDirect(WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS));

        // Stage 2, settlement: both standards converge, each with its own account codes.
        assertGl("IFRS_BS_PNL", Map.of(
                "1000", "10015.00", "1010", "8000.00", "1020", "2015.00",
                "2000", "10000.00", "2010", "10000.00", "2020", "0.00",
                "4000", "15.00", "4010", "15.00"));
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10015.00", "A100", "8000.00", "A200", "2015.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "15.00", "P100", "15.00"));

        assertBooked(bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}"));

        // Stage 3, Storno across both PKOs: back to the state after the deposit.
        assertGl("IFRS_BS_PNL", Map.of(
                "1000", "10000.00", "1010", "10000.00", "1020", "0.00",
                "2000", "10000.00", "2010", "10000.00", "2020", "0.00",
                "4000", "0.00", "4010", "0.00"));
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10000.00", "A100", "10000.00", "A200", "0.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "0.00", "P100", "0.00"));

        // A reversed order is closed: nothing booked now could ever be reversed. A repeated Storno is a no-op.
        assertRejected(bookDirect(WIRE, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", WIRE_AMOUNTS), "already reversed");
        HttpResponse<String> stornoAgain = bookDirect(WIRE, "WIRE_OUT", "REVERSED", "ACC_CLIENT_B", "{}");
        assertThat(stornoAgain.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stornoAgain.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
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
        return post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": %s, "eventStatus": "%s", "clientAccountId": "%s", "amounts": %s}"""
                .formatted(refId, bizType == null ? "null" : '"' + bizType + '"', eventStatus, clientAccountId, amounts));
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
                "--accounting.url=" + (accountingUrl == null ? "" : accountingUrl));
    }

    private static String url(ConfigurableApplicationContext ctx) {
        return "http://localhost:" + ctx.getEnvironment().getProperty("local.server.port");
    }




    private static void assertGl(String balstruId, Map<String, String> expected) throws Exception {
        HttpResponse<String> res = get(url(gl) + "/gl/" + balstruId);
        assertThat(res.statusCode()).as(res.body()).isEqualTo(200);
        JsonNode report = JSON.readTree(res.body());
        Map<String, String> actual = new TreeMap<>();
        for (JsonNode account : report.get("accounts")) {
            actual.put(account.get("balaccId").asString(), account.get("amount").decimalValue().setScale(2).toPlainString());
        }
        assertThat(actual).as(balstruId).isEqualTo(new TreeMap<>(expected));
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
