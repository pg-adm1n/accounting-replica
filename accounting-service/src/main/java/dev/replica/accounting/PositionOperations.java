package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import dev.replica.common.BookScope;
import dev.replica.common.BookingRequest;
import dev.replica.common.BookingResult;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
class PositionOperations {
    private final JdbcTemplate db;
    private final BookEngine engine;
    private final Clock clock;
    private final TradeCharges charges;
    private final PeriodPostings postings;

    PositionOperations(
            JdbcTemplate db,
            BookEngine engine,
            Clock clock,
            TradeCharges charges,
            PeriodPostings postings) {
        this.postings = postings;
        this.db = db;
        this.engine = engine;
        this.clock = clock;
        this.charges = charges;
    }

    @GetMapping("/bookings/fee")
    TradeCharges.Quote fee(
            @RequestParam String schedule,
            @RequestParam String bizType,
            @RequestParam String currency,
            @RequestParam java.math.BigDecimal principal,
            @RequestParam LocalDate tradeDate) {
        return charges.quote(schedule, bizType, currency, principal, tradeDate);
    }

    record Change(String posId, String state, String reason, Long version) {}

    record Open(String pko, String accountId, String asset, String reason) {}

    @PostMapping("/positions/open")
    @Transactional
    public String open(@RequestBody Open request) {
        if (request.reason() == null || request.reason().isBlank())
            throw rejected("Reason required");
        String id =
                db
                        .queryForList(
                                """
                                INSERT INTO position(pos_id,account_id,pko_code,pos_type,asset,asset_kind,container_id)
                                SELECT p.pko_code||'/'||c.account_id||'/'||a.asset,c.account_id,p.pko_code,c.pos_type,
                                       a.asset,a.asset_kind,c.container_id
                                FROM position_container c CROSS JOIN pko p CROSS JOIN asset_master a
                                WHERE c.account_id=? AND a.asset=? AND p.pko_code=?
                                AND ((a.asset_kind='SECURITY' AND c.pos_type IN ('CLIENT_SECURITIES','CUSTODY_SECURITIES'))
                                 OR (a.asset_kind='CASH' AND c.pos_type IN ('BANK_CASH','CLIENT_CASH')))
                                AND ? BETWEEN c.valid_from AND coalesce(c.valid_to,'infinity')
                                AND ? BETWEEN a.valid_from AND coalesce(a.valid_to,'infinity')
                                ON CONFLICT DO NOTHING RETURNING pos_id
                                """,
                                String.class,
                                request.accountId(),
                                request.asset(),
                                request.pko(),
                                LocalDate.now(clock),
                                LocalDate.now(clock))
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Invalid or existing position"));
        log(id, null, "ACTIVE", request.reason());
        return id;
    }

    @GetMapping("/positions/state")
    List<Map<String, Object>> state(@RequestParam String posId) {
        return db.queryForList(
                """
                SELECT p.state,p.version,t.old_state,t.new_state,t.actor,t.reason,t.recorded_at FROM position p
                LEFT JOIN position_transition t USING(pos_id) WHERE p.pos_id=? ORDER BY t.id
                """,
                posId);
    }

    @Transactional
    @PostMapping("/positions/state")
    public List<Map<String, Object>> change(@RequestBody Change change) {
        if (change.reason() == null
                || change.reason().isBlank()
                || change.state() == null
                || change.version() == null) throw rejected("Reason, state and version required");
        db.queryForList("SELECT pg_advisory_xact_lock(9182,1)");
        var row =
                db
                        .queryForList(
                                """
                                SELECT state,actual_balance=0 AND contractual_balance=0 AS empty,account_id,pos_type
                                FROM position WHERE pos_id=? AND version=? FOR UPDATE
                                """,
                                change.posId(),
                                change.version())
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Unknown position or stale version"));
        String old = (String) row.get("state");
        boolean valid =
                switch (change.state()) {
                    case "ACTIVE" -> old.equals("FROZEN") || old.equals("INACTIVE");
                    case "FROZEN" -> old.equals("ACTIVE");
                    case "INACTIVE" -> old.equals("ACTIVE") || old.equals("FROZEN");
                    case "CLOSED" -> old.equals("INACTIVE");
                    default -> false;
                };
        if (!valid) throw rejected("Invalid position transition");
        if (change.state().equals("CLOSED") || change.state().equals("INACTIVE")) {
            if (!List.of("CLIENT_CASH", "CLIENT_SECURITIES").contains(row.get("pos_type"))
                    || !Boolean.TRUE.equals(row.get("empty"))
                    || db.queryForObject(
                            """
                            SELECT EXISTS(SELECT FROM position_open_item WHERE remaining>0 AND (client_account_id=? OR depot_id=?))
                            """,
                            Boolean.class,
                            row.get("account_id"),
                            row.get("account_id")))
                throw rejected("Nonzero, pending or system position");
        }
        if (List.of("INACTIVE", "CLOSED").contains(change.state())
                && postings.pending(change.posId())) throw rejected("Active cash plan");
        db.update(
                "UPDATE position SET state=?,version=version+1 WHERE pos_id=?",
                change.state(),
                change.posId());
        log(change.posId(), old, change.state(), change.reason());
        return state(change.posId());
    }

    private void log(String id, String from, String to, String reason) {
        db.update(
                "INSERT INTO position_transition(pos_id,old_state,new_state,actor,reason)"
                        + " VALUES(?,?,?,?,?)",
                id,
                from,
                to,
                BookScope.actor(),
                reason);
    }

    record Amendment(BookingRequest reversal, BookingRequest replacement, String reason) {}

    @Transactional
    @PostMapping("/bookings/replace")
    public List<BookingResult> replace(@RequestBody Amendment request) {
        var old = request.reversal();
        var fresh = request.replacement();
        if (old == null
                || fresh == null
                || old.refId() == null
                || fresh.refId() == null
                || old.refId().equals(fresh.refId())
                || !"REVERSED".equals(old.eventStatus())
                || !("TEMP_BOOKED".equals(fresh.eventStatus())
                        || "BOOKED".equals(fresh.eventStatus()))
                || request.reason() == null
                || request.reason().isBlank()
                || old.eventId() == null
                || fresh.eventId() == null)
            throw rejected("Provide reversal and replacement events");
        for (String ref : List.of(old.refId(), fresh.refId()).stream().sorted().toList())
            db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", ref);
        boolean replay =
                db.queryForObject(
                        """
                        SELECT EXISTS(SELECT FROM replacement_order WHERE original=? AND replacement=? AND reason=?)
                        """,
                        Boolean.class,
                        old.refId(),
                        fresh.refId(),
                        request.reason());
        if (!replay
                && db.queryForObject(
                        """
                        SELECT EXISTS(SELECT FROM booking_event WHERE ref_id=? OR (ref_id=? AND event_status='REVERSED'))
                        """,
                        Boolean.class,
                        fresh.refId(),
                        old.refId())) throw rejected("Original inactive or replacement exists");
        if (java.util.Objects.requireNonNullElse(fresh.bookingDate(), LocalDate.now(clock))
                .isBefore(
                        java.util.Objects.requireNonNullElse(
                                old.bookingDate(), LocalDate.now(clock))))
            throw rejected("Replacement predates reversal");
        var results = List.of(engine.book(old), engine.book(fresh));
        if (!replay)
            db.update(
                    "INSERT INTO replacement_order(original,replacement,reason) VALUES(?,?,?)",
                    old.refId(),
                    fresh.refId(),
                    request.reason());
        return results;
    }
}
