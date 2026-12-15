package dev.replica.order;

import dev.replica.common.BookingRequest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/orders")
class OrderController {

    /** Allowed status transitions per order type; every new status is booked in accounting-service. */
    static final Map<String, Map<String, Set<String>>> WORKFLOW = Map.of(
            "DEPOSIT", Map.of(
                    "NEW", Set.of("BOOKED"),
                    "BOOKED", Set.of("REVERSED")),
            "WIRE_OUT", Map.of(
                    "NEW", Set.of("TEMP_BOOKED"),
                    "TEMP_BOOKED", Set.of("BOOKED", "REVERSED"),
                    "BOOKED", Set.of("REVERSED")));

    /** NUMERIC(19, 2) in accounting holds at most 17 integer digits. */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1E17");

    private static final TypeReference<Map<String, BigDecimal>> AMOUNTS = new TypeReference<>() {
    };

    record CreateOrder(String bizType, String clientAccountId, Map<String, BigDecimal> amounts) {
    }

    record ChangeStatus(String status) {
    }

    record Order(String orderId, String bizType, String clientAccountId, Map<String, BigDecimal> amounts, String status) {
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final RestClient accounting;

    OrderController(JdbcTemplate jdbc, JsonMapper json, RestClient accountingClient) {
        this.jdbc = jdbc;
        this.json = json;
        this.accounting = accountingClient;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Order create(@RequestBody CreateOrder req) {
        if (req.bizType() == null || !WORKFLOW.containsKey(req.bizType())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bizType must be one of " + WORKFLOW.keySet());
        }
        if (req.clientAccountId() == null || req.clientAccountId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "clientAccountId is required");
        }
        if (req.amounts() == null || req.amounts().isEmpty()
                || req.amounts().values().stream().anyMatch(a -> a == null || a.signum() <= 0
                        || a.stripTrailingZeros().scale() > 2 || a.compareTo(MAX_AMOUNT) >= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "amounts must be positive, below 1E17, with at most 2 decimals");
        }
        String orderId = "ORD-" + jdbc.queryForObject("SELECT nextval('order_no')", Long.class);
        jdbc.update("""
                INSERT INTO orders (order_id, biz_type, client_account_id, amounts, status)
                VALUES (?, ?, ?, ?::jsonb, 'NEW')""",
                orderId, req.bizType(), req.clientAccountId(), json.writeValueAsString(req.amounts()));
        return find(orderId, false);
    }

    @GetMapping("/{orderId}")
    Order get(@PathVariable String orderId) {
        return find(orderId, false);
    }

    /**
     * Moves the order and books the new event status. The order row stays locked across the
     * accounting call, so two transitions of one order cannot interleave. Accounting is idempotent
     * per (order, PKO, event status): if this commit fails after accounting succeeded, retrying the
     * same transition books nothing twice.
     */
    @PostMapping("/{orderId}/status")
    @Transactional
    Order changeStatus(@PathVariable String orderId, @RequestBody ChangeStatus req) {
        if (req.status() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status is required");
        }
        Order order = find(orderId, true);
        if (!WORKFLOW.get(order.bizType()).getOrDefault(order.status(), Set.of()).contains(req.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Illegal transition %s -> %s for %s".formatted(order.status(), req.status(), order.bizType()));
        }
        accounting.post()
                .uri("/bookings")
                .body(new BookingRequest(orderId, order.bizType(), req.status(), order.clientAccountId(), order.amounts()))
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, (request, response) -> {
                    throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,
                            "Accounting rejected the booking: " + new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8));
                })
                .toBodilessEntity();
        jdbc.update("UPDATE orders SET status = ?, updated_at = now() WHERE order_id = ?", req.status(), orderId);
        return find(orderId, false);
    }

    private Order find(String orderId, boolean forUpdate) {
        return jdbc.query("""
                SELECT order_id, biz_type, client_account_id, amounts::text, status
                FROM orders WHERE order_id = ?""" + (forUpdate ? " FOR UPDATE" : ""),
                (rs, i) -> new Order(rs.getString(1), rs.getString(2), rs.getString(3),
                        json.readValue(rs.getString(4), AMOUNTS), rs.getString(5)),
                orderId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown order " + orderId));
    }
}
