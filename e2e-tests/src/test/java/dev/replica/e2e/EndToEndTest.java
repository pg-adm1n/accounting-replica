package dev.replica.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.replica.accounting.AccountingApplication;
import dev.replica.gl.GlApplication;
import dev.replica.order.OrderApplication;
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
 * Deposit -> wire out (trade date) -> settlement -> Storno, through the public REST APIs of all
 * three services, checking both GL structures after every step.
 */
class EndToEndTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static EmbeddedPostgres pg;
    private static ConfigurableApplicationContext accounting;
    private static ConfigurableApplicationContext orders;
    private static ConfigurableApplicationContext gl;

    @BeforeAll
    static void start() throws Exception {
        pg = EmbeddedPostgres.builder().start();
        try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            for (String db : new String[] {"accounting", "orders", "gl"}) {
                s.execute("CREATE DATABASE " + db);
            }
        }
        accounting = boot(AccountingApplication.class, AccountingApplication.CONFIG_NAME, "accounting", null);
        orders = boot(OrderApplication.class, OrderApplication.CONFIG_NAME, "orders", url(accounting));
        gl = boot(GlApplication.class, GlApplication.CONFIG_NAME, "gl", url(accounting));
    }

    @AfterAll
    static void stop() throws Exception {
        for (ConfigurableApplicationContext ctx : new ConfigurableApplicationContext[] {gl, orders, accounting}) {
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
        String deposit = createOrder("DEPOSIT", "ACC_CLIENT_A", "{\"PRINCIPAL\": 10000.00}");
        assertThat(changeStatus(deposit, "BOOKED").statusCode()).isEqualTo(200);

        String wire = createOrder("WIRE_OUT", "ACC_CLIENT_B", "{\"PRINCIPAL\": 2000.00, \"FEE\": 15.00}");
        assertThat(changeStatus(wire, "TEMP_BOOKED").statusCode()).isEqualTo(200);

        // Stage 1, trade date: IFRS books the overdraft, suspense and fee; Local GAAP waits for settlement.
        Map<String, String> ifrsTradeDate = Map.of(
                "1000", "12015.00", "1010", "10000.00", "1020", "2015.00",
                "2000", "12000.00", "2010", "10000.00", "2020", "2000.00",
                "4000", "15.00", "4010", "15.00");
        assertGl("IFRS_BS_PNL", ifrsTradeDate);
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10000.00", "A100", "10000.00", "A200", "0.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "0.00", "P100", "0.00"));

        // Replaying a booking straight to accounting posts nothing and changes no balance.
        HttpResponse<String> replay = post(url(accounting) + "/bookings", """
                {"refId": "%s", "bizType": "WIRE_OUT", "eventStatus": "TEMP_BOOKED",
                 "clientAccountId": "ACC_CLIENT_B", "amounts": {"PRINCIPAL": 2000.00, "FEE": 15.00}}""".formatted(wire));
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replay.body()).get("postedTxIdsByPko").isEmpty()).isTrue();
        assertGl("IFRS_BS_PNL", ifrsTradeDate);

        assertThat(changeStatus(wire, "BOOKED").statusCode()).isEqualTo(200);

        // Stage 2, settlement: both standards converge, each with its own account codes.
        assertGl("IFRS_BS_PNL", Map.of(
                "1000", "10015.00", "1010", "8000.00", "1020", "2015.00",
                "2000", "10000.00", "2010", "10000.00", "2020", "0.00",
                "4000", "15.00", "4010", "15.00"));
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10015.00", "A100", "8000.00", "A200", "2015.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "15.00", "P100", "15.00"));

        // The order workflow refuses going back; nothing reaches accounting.
        assertThat(changeStatus(wire, "TEMP_BOOKED").statusCode()).isEqualTo(409);

        assertThat(changeStatus(wire, "REVERSED").statusCode()).isEqualTo(200);

        // Stage 3, Storno across both PKOs: back to the state after the deposit.
        assertGl("IFRS_BS_PNL", Map.of(
                "1000", "10000.00", "1010", "10000.00", "1020", "0.00",
                "2000", "10000.00", "2010", "10000.00", "2020", "0.00",
                "4000", "0.00", "4010", "0.00"));
        assertGl("LGAAP_BS_PNL", Map.of(
                "A000", "10000.00", "A100", "10000.00", "A200", "0.00",
                "L000", "10000.00", "L100", "10000.00", "P000", "0.00", "P100", "0.00"));
        assertThat(orderStatus(wire)).isEqualTo("REVERSED");

        // A reversed order is closed in the ledger too, even if order-service lost the REVERSED response.
        HttpResponse<String> afterStorno = bookDirect(wire, "WIRE_OUT", "BOOKED", "ACC_CLIENT_B", "{\"PRINCIPAL\": 2000.00, \"FEE\": 15.00}");
        assertThat(afterStorno.statusCode()).isEqualTo(422);
        assertThat(afterStorno.body()).contains("already reversed");
    }

    @Test
    void accountingRejectsBookingsThatWouldPostNothingOrTheWrongThing() throws Exception {
        // Each case must be rejected with nothing claimed: a later valid booking for the same ref still posts.
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{}"), "Nothing to book");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCPAL\": 1.00}"), "PRINCPAL");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00, \"FEE\": 1.00}"), "FEE");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_FEE_INC", "{\"PRINCIPAL\": 1.00}"), "not a client account");
        assertRejected(bookDirect("V-1", "DEPOSIT", "BOOKED", "ACC_CLIENT_A", "{\"PRINCIPAL\": 100000000000000000.00}"), "below 1E17");
        assertThat(accountingRows("SELECT count(*) FROM booking_batch WHERE ref_id = 'V-1'")).isZero();

        assertThat(post(url(orders) + "/orders", "{\"clientAccountId\": \"ACC_CLIENT_A\", \"amounts\": {\"PRINCIPAL\": 1}}").statusCode())
                .isEqualTo(400);
        assertThat(post(url(orders) + "/orders", "{\"bizType\": \"DEPOSIT\", \"clientAccountId\": \"ACC_CLIENT_A\", \"amounts\": {\"PRINCIPAL\": 100000000000000000}}").statusCode())
                .isEqualTo(400);
        String order = createOrder("DEPOSIT", "ACC_CLIENT_A", "{\"PRINCIPAL\": 1.00}");
        assertThat(post(url(orders) + "/orders/" + order + "/status", "{}").statusCode()).isEqualTo(400);
        assertThat(orderStatus(order)).isEqualTo("NEW");
    }

    @Test
    void accountingRejectsUnroutedBookingsAndOrderKeepsItsStatus() throws Exception {
        HttpResponse<String> unrouted = post(url(accounting) + "/bookings", """
                {"refId": "X-1", "bizType": "DEPOSIT", "eventStatus": "TEMP_BOOKED",
                 "clientAccountId": "ACC_CLIENT_A", "amounts": {"PRINCIPAL": 1.00}}""");
        assertThat(unrouted.statusCode()).isEqualTo(422);

        // Unknown client account: accounting rejects, so the order must stay NEW.
        String order = createOrder("DEPOSIT", "ACC_UNKNOWN", "{\"PRINCIPAL\": 5.00}");
        HttpResponse<String> rejected = changeStatus(order, "BOOKED");
        assertThat(rejected.statusCode()).isEqualTo(422);
        assertThat(rejected.body()).contains("No position for account ACC_UNKNOWN");
        assertThat(orderStatus(order)).isEqualTo("NEW");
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
                {"refId": "%s", "bizType": "%s", "eventStatus": "%s", "clientAccountId": "%s", "amounts": %s}"""
                .formatted(refId, bizType, eventStatus, clientAccountId, amounts));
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

    private static String createOrder(String bizType, String clientAccountId, String amounts) throws Exception {
        HttpResponse<String> res = post(url(orders) + "/orders", """
                {"bizType": "%s", "clientAccountId": "%s", "amounts": %s}""".formatted(bizType, clientAccountId, amounts));
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return JSON.readTree(res.body()).get("orderId").asString();
    }

    private static HttpResponse<String> changeStatus(String orderId, String status) throws Exception {
        return post(url(orders) + "/orders/" + orderId + "/status", "{\"status\": \"" + status + "\"}");
    }

    private static String orderStatus(String orderId) throws Exception {
        return JSON.readTree(get(url(orders) + "/orders/" + orderId).body()).get("status").asString();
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
