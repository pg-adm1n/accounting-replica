package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import dev.replica.common.BookingRequest;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Called inside the order lock and the journal transaction. */
@Component
class OrderLedger {
    private final JdbcTemplate db;

    OrderLedger(JdbcTemplate db) {
        this.db = db;
    }

    private record Terms(
            String type,
            String account,
            String depot,
            String asset,
            String currency,
            String counter,
            LocalDate due,
            boolean reversed) {}

    /** A null key means a verified retry. */
    String register(BookingRequest r, LocalDate date) {
        if ("REBOOKED".equals(r.eventStatus())) throw rejected("REBOOKED reserved for rebooks");
        if (!java.util.Set.of("BOOKED", "TEMP_BOOKED", "REVERSED").contains(r.eventStatus())) {
            throw rejected("Unknown booking status");
        }
        if (r.eventId() != null && r.eventId().isBlank()
                || r.source() != null && r.source().isBlank()
                || r.eventVersion() != null && r.eventVersion() < 1) {
            throw rejected("Invalid event identity");
        }
        String source = Objects.requireNonNullElse(r.source(), "REST");
        long version = Objects.requireNonNullElse(r.eventVersion(), 1L);
        String key =
                r.eventId() == null
                        ? hash("legacy", r.refId(), r.eventStatus())
                        : hash("event", source, r.eventId());
        var fields =
                new java.util.ArrayList<Object>(
                        Arrays.asList(
                                r.refId(),
                                r.bizType(),
                                r.eventStatus(),
                                r.clientAccountId(),
                                r.bookingDate(),
                                r.depotId(),
                                r.assetId(),
                                r.cash(),
                                r.counterCurrency(),
                                r.dueDate(),
                                r.isPartialSettlement(),
                                source,
                                version));
        // Keep V5 hashes valid when the optional dates are absent.
        if (r.tradeDate() != null || r.settlementDate() != null || r.valueDate() != null) {
            fields.addAll(Arrays.asList("DATES", r.tradeDate(), r.settlementDate(), r.valueDate()));
        }
        if (r.feeSchedule() != null) fields.addAll(Arrays.asList("SCHEDULE", r.feeSchedule()));
        new TreeMap<>(r.amounts())
                .forEach(
                        (kind, amount) -> {
                            fields.add(kind);
                            fields.add(amount.stripTrailingZeros());
                        });
        String digest = hash(fields.toArray());
        if (db.queryForObject(
                "SELECT EXISTS(SELECT FROM legacy_orders_for_review WHERE ref_id=?)",
                Boolean.class,
                r.refId())) {
            throw rejected("Legacy order requires review of original terms");
        }
        Terms terms =
                db
                        .query(
                                """
                                SELECT biz_type,client_account_id,depot_id,asset_id,currency,counter_currency,due_date,
                                       bool_or(event_status='REVERSED') OVER ()
                                FROM booking_event WHERE ref_id=? ORDER BY event_status='TEMP_BOOKED' DESC, recorded_at LIMIT 1
                                """,
                                (rs, i) ->
                                        new Terms(
                                                rs.getString(1),
                                                rs.getString(2),
                                                rs.getString(3),
                                                rs.getString(4),
                                                rs.getString(5),
                                                rs.getString(6),
                                                rs.getObject(7, LocalDate.class),
                                                rs.getBoolean(8)),
                                r.refId())
                        .stream()
                        .findFirst()
                        .orElse(null);
        boolean reverse = "REVERSED".equals(r.eventStatus());
        if (terms != null && terms.reversed() && !reverse) {
            throw rejected("Order already reversed");
        }
        if (terms != null && !terms.type().equals(r.bizType()))
            throw rejected("Order mismatch: is a " + terms.type() + ", not a " + r.bizType());
        if (db.queryForObject(
                "SELECT EXISTS(SELECT FROM booking_event WHERE event_key=?)", Boolean.class, key)) {
            return replay(key, digest);
        }
        if (terms != null && terms.reversed()) {
            throw rejected("Order already reversed");
        }
        if (terms != null
                && (!terms.type().equals(r.bizType())
                        || !terms.account().equals(r.clientAccountId()))) {
            throw rejected("Order business type or client mismatch");
        }
        if (terms != null
                && r.eventId() == null
                && db.queryForObject(
                        """
                        SELECT EXISTS(SELECT FROM booking_event WHERE ref_id=? AND event_status=? AND source='V6'
                          AND event_key LIKE 'v6/%')
                        """,
                        Boolean.class, r.refId(), r.eventStatus())) {
            Map<String, BigDecimal> recorded = new TreeMap<>();
            db.query(
                    """
                    SELECT book_kind,amount FROM booking_event JOIN event_component USING(event_key)
                    WHERE ref_id=? AND event_status=? AND event_key LIKE 'v6/%'
                    """,
                    rs -> {
                        recorded.put(rs.getString(1), rs.getBigDecimal(2));
                    },
                    r.refId(),
                    r.eventStatus());
            if (recorded.keySet().equals(r.amounts().keySet())
                    && recorded.entrySet().stream()
                            .allMatch(e -> e.getValue().compareTo(r.amounts().get(e.getKey())) == 0)
                    && Objects.equals(terms.asset(), r.assetId())
                    && Objects.equals(terms.depot(), r.depotId())
                    && "USD".equals(r.cash())
                    && r.counterCurrency() == null
                    && !r.isPartialSettlement()
                    && r.feeSchedule() == null
                    && r.valueDate() == null
                    && r.tradeDate() == null
                    && r.settlementDate() == null
                    && r.dueDate() == null
                    && r.eventVersion() == null) return null;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Different legacy request");
        }
        LocalDate due = terms == null ? r.dueDate() : terms.due();
        if (terms != null && r.dueDate() != null && !r.dueDate().equals(due)) {
            throw rejected("Settlement due date mismatch");
        }
        if (reverse) {
            if (terms == null || !r.amounts().isEmpty() || r.isPartialSettlement()) {
                throw rejected("Reversal requires an existing order and empty amounts");
            }
            if (r.depotId() != null && !r.depotId().equals(terms.depot())
                    || r.assetId() != null && !r.assetId().equals(terms.asset())
                    || r.currency() != null && !r.currency().equals(terms.currency())
                    || r.counterCurrency() != null
                            && !r.counterCurrency().equals(terms.counter())) {
                throw rejected("Reversal terms mismatch");
            }
        } else {
            boolean staged =
                    switch (r.bizType()) {
                        case "WIRE_OUT", "SEC_BUY", "SEC_SELL" -> true;
                        default -> false;
                    };
            boolean settlement = staged && "BOOKED".equals(r.eventStatus());
            if (r.isPartialSettlement() && (!settlement || r.eventId() == null)) {
                throw rejected("Partial settlement requires BOOKED and eventId");
            }
            if (!settlement && due != null && !staged) {
                throw rejected("Invalid settlement due date");
            }
            if (settlement) {
                if (terms == null) throw rejected("Missing TEMP_BOOKED before settlement");
                if (!Objects.equals(terms.asset(), r.assetId())
                        || !Objects.equals(terms.depot(), r.depotId())) {
                    throw rejected(
                            "Order booked CUSTODY_SECURITIES on another depot or security and must"
                                + " settle what its TEMP_BOOKED booked");
                }
                if (!terms.currency().equals(r.cash())) throw rejected("Currency mismatch");
                settle(r);
            } else if (terms != null) {
                throw rejected("Order already exists");
            }
            if ("FX_SPOT".equals(r.bizType())) {
                if (r.counterCurrency() == null || r.counterCurrency().equals(r.cash())) {
                    throw rejected("FX requires two different currencies");
                }
            } else if (r.counterCurrency() != null) throw rejected("Unexpected counterCurrency");
            if (!r.bizType().matches("SEC_.*|FUT_.*|OPT_.*|VAR_MARGIN_.*")
                    && (r.assetId() != null || r.depotId() != null)) {
                throw rejected("Unexpected security terms");
            }
        }
        long last =
                db.queryForObject(
                        """
                        SELECT coalesce(max(event_version) FILTER(WHERE sequenced),0)
                        FROM booking_event WHERE ref_id=?
                        """,
                        Long.class,
                        r.refId());
        if (last > 0 || r.eventVersion() != null) {
            if (r.eventVersion() == null || version != last + 1 || last == 0 && terms != null)
                throw rejected("Expected next event version " + (last + 1));
        }
        LocalDate trade =
                terms == null
                        ? Objects.requireNonNullElse(r.tradeDate(), date)
                        : db.queryForObject(
                                """
                                SELECT coalesce(trade_date,booking_date) FROM booking_event
                                WHERE ref_id=? AND event_status IN ('TEMP_BOOKED','BOOKED') ORDER BY recorded_at LIMIT 1
                                """,
                                LocalDate.class,
                                r.refId());
        LocalDate settled =
                r.eventStatus().equals("BOOKED")
                        ? Objects.requireNonNullElse(r.settlementDate(), date)
                        : null;
        if (trade.isAfter(date)
                || r.tradeDate() != null && !trade.equals(r.tradeDate())
                || settled == null && r.settlementDate() != null
                || settled != null && (settled.isBefore(trade) || settled.isAfter(date))
                || due != null && due.isBefore(trade))
            throw rejected("Invalid trade or settlement dates");
        int inserted =
                db.update(
                        """
                        INSERT INTO booking_event(event_key,ref_id,event_status,source,event_id,event_version,payload_hash,
                          biz_type,client_account_id,depot_id,asset_id,currency,counter_currency,booking_date,due_date,trade_date,settlement_date,value_date,sequenced,actor,fee_schedule)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
                        key,
                        r.refId(),
                        r.eventStatus(),
                        source,
                        r.eventId(),
                        version,
                        digest,
                        r.bizType(),
                        r.clientAccountId(),
                        reverse ? terms.depot() : r.depotId(),
                        reverse ? terms.asset() : r.assetId(),
                        reverse ? terms.currency() : r.cash(),
                        reverse ? terms.counter() : r.counterCurrency(),
                        date,
                        due,
                        trade,
                        settled,
                        r.valueDate(),
                        r.eventVersion() != null,
                        dev.replica.common.BookScope.actor(),
                        r.feeSchedule());
        if (inserted == 0) return replay(key, digest);
        r.amounts()
                .forEach(
                        (kind, value) ->
                                db.update(
                                        "INSERT INTO event_component VALUES(?,?,?)",
                                        key,
                                        kind,
                                        value));
        if (terms == null) {
            snapshotRules(r, 0);
            db.update(
                    "INSERT INTO order_required SELECT ?,book_kind FROM required_book_kind WHERE"
                            + " biz_type=?",
                    r.refId(),
                    r.bizType());
        }
        return key;
    }

    void snapshotRules(BookingRequest r, int generation) {
        db.update(
                """
                INSERT INTO order_rule
                SELECT ?,r.pko_code,r.event_status,r.rule_id,r.book_kind,r.target_role,a.account_id,
                       r.side,r.affects_contractual,r.affects_actual,?
                FROM pko_routing route JOIN active_booking_rule r USING(biz_type,pko_code,event_status)
                LEFT JOIN system_account a ON a.role=r.target_role
                WHERE r.biz_type=?
                """,
                r.refId(),
                generation,
                r.bizType());
        if (db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM pko_routing pr WHERE pr.biz_type=? AND NOT EXISTS(
                                      SELECT FROM current_order_rule r WHERE r.ref_id=? AND r.pko_code=pr.pko_code
                                        AND r.event_status=pr.event_status))
                """,
                Boolean.class,
                r.bizType(),
                r.refId())) throw rejected("Incomplete PKO routing");
    }

    private String replay(String key, String digest) {
        if (!digest.equals(
                db.queryForObject(
                        "SELECT payload_hash FROM booking_event WHERE event_key=?",
                        String.class,
                        key))) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Event identity reused with different contents");
        }
        return null;
    }

    private void settle(BookingRequest r) {
        Map<String, BigDecimal> remaining = new TreeMap<>();
        db.query(
                "SELECT book_kind,remaining FROM position_open_item WHERE ref_id=?",
                rs -> {
                    remaining.put(rs.getString(1), rs.getBigDecimal(2));
                },
                r.refId());
        for (var component : r.amounts().entrySet()) {
            BigDecimal available = remaining.get(component.getKey());
            if (available == null || available.compareTo(component.getValue()) < 0) {
                throw rejected("Unagreed or excess settlement of " + component.getKey());
            }
            remaining.put(component.getKey(), available.subtract(component.getValue()));
        }
        boolean finished = remaining.values().stream().allMatch(v -> v.signum() == 0);
        if (!finished
                && (!r.isPartialSettlement()
                        || remaining.get("PRINCIPAL").signum() == 0
                        || remaining.getOrDefault("QUANTITY", BigDecimal.ONE).signum() == 0)) {
            throw rejected(
                    "Full settlement must match every outstanding component and must settle what"
                        + " its TEMP_BOOKED booked");
        }
    }

    static String hash(Object... values) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (Object v : values) {
                String s = Objects.toString(v, "");
                digest.update(
                        ((v == null ? -1 : s.length()) + ":" + s).getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
