package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import static java.math.BigDecimal.ZERO;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Replays dated custody movements. Customer quantities and proceeds here are customer-positive. */
@Component
class CostLedger {
    private final JdbcTemplate db;

    CostLedger(JdbcTemplate db) {
        this.db = db;
    }

    record Lot(long txId, String refId, LocalDate date, BigDecimal quantity, BigDecimal cost) {}

    record Disposal(long txId, long lotTxId, BigDecimal quantity, BigDecimal cost) {}

    record Inventory(
            String posId,
            String currency,
            BigDecimal quantity,
            BigDecimal cost,
            BigDecimal realized,
            List<Lot> lots,
            List<Disposal> disposals) {}

    private record Trade(
            long id,
            String ref,
            LocalDate date,
            String currency,
            BigDecimal quantity,
            BigDecimal value) {}

    void lockHolding(String key) {
        db.queryForList(
                """
                SELECT pg_advisory_xact_lock(9183,hashtext(depot_id||'/'||asset_id))
                FROM booking_event WHERE event_key=? AND depot_id IS NOT NULL AND asset_id IS NOT NULL
                """,
                key);
    }

    void verify(String key) {
        if (db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM booking_event e JOIN booking_event other
                    ON e.depot_id=other.depot_id AND e.asset_id=other.asset_id
                    AND e.currency<>other.currency
                    WHERE e.event_key=? AND e.event_status<>'REVERSED'
                    AND NOT EXISTS(SELECT FROM booking_event r WHERE r.ref_id=other.ref_id AND r.event_status='REVERSED'))
                """,
                Boolean.class,
                key)) throw rejected("Mixed lot currencies");
        for (String id :
                db.queryForList(
                        """
                        SELECT DISTINCT t.pos_id FROM booking_tx t JOIN position p USING(pos_id)
                        WHERE event_key=? AND p.pos_type='CLIENT_SECURITIES'
                        """,
                        String.class,
                        key)) {
            if (db.queryForObject(
                    """
                    SELECT EXISTS(SELECT FROM (
                      SELECT sum(contractual_delta) OVER w AS c,sum(actual_delta) OVER w AS a
                      FROM booking_tx WHERE pos_id=? WINDOW w AS (ORDER BY booking_date,tx_id)
                    ) running WHERE c>0 OR a>0)
                    """,
                    Boolean.class,
                    id)) throw rejected("Insufficient securities for " + id);
            inventory(id, LocalDate.of(9999, 12, 31), false);
        }
    }

    Inventory inventory(String id, LocalDate date, boolean average) {
        if (!db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM position WHERE pos_id=? AND pos_type='CLIENT_SECURITIES')
                """,
                Boolean.class,
                id)) throw rejected("Client securities position required");
        if (db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM effective_tx WHERE pos_id=? AND effective_key IS NULL AND booking_date<=?)
                """,
                Boolean.class,
                id,
                date)) throw rejected("Legacy security cost requires review");
        List<Trade> trades =
                db.query(
                        """
                        SELECT t.tx_id,t.ref_id,t.booking_date,e.currency,-t.actual_delta,
                               sum(CASE WHEN c.book_kind IN ('PRINCIPAL','ACCRUED_INTEREST') OR e.biz_type='SEC_BUY' THEN c.amount ELSE -c.amount END)
                        FROM effective_tx t JOIN booking_event e ON t.effective_key=e.event_key JOIN event_component c ON c.event_key=e.event_key
                        WHERE t.pos_id=? AND t.booking_date<=? AND t.event_status='BOOKED' AND c.book_kind<>'QUANTITY'
                          AND NOT EXISTS(SELECT FROM booking_tx s WHERE s.storno_of=t.tx_id AND s.booking_date<=?)
                        GROUP BY t.tx_id,t.ref_id,t.booking_date,t.actual_delta,e.currency ORDER BY t.booking_date,t.tx_id
                        """,
                        (rs, i) ->
                                new Trade(
                                        rs.getLong(1),
                                        rs.getString(2),
                                        rs.getObject(3, LocalDate.class),
                                        rs.getString(4),
                                        rs.getBigDecimal(5),
                                        rs.getBigDecimal(6)),
                        id,
                        date,
                        date);
        var lots = new ArrayDeque<Lot>();
        var disposals = new ArrayList<Disposal>();
        String currency = null;
        BigDecimal quantity = ZERO, cost = ZERO, realized = ZERO;
        for (Trade trade : trades) {
            if (currency != null && !currency.equals(trade.currency()))
                throw rejected("Mixed lot currencies");
            currency = trade.currency();
            quantity = quantity.add(trade.quantity());
            if (trade.quantity().signum() > 0) {
                cost = cost.add(trade.value());
                if (average) lots.clear();
                lots.addLast(
                        new Lot(
                                trade.id(),
                                trade.ref(),
                                trade.date(),
                                average ? quantity : trade.quantity(),
                                average ? cost : trade.value()));
                continue;
            }
            if (quantity.signum() < 0) throw rejected("Sale would consume unavailable lots");
            BigDecimal left = trade.quantity().negate();
            realized = realized.add(trade.value());
            while (left.signum() > 0) {
                Lot lot = lots.removeFirst();
                BigDecimal take = left.min(lot.quantity());
                BigDecimal allocated =
                        lot.cost()
                                .multiply(take)
                                .divide(lot.quantity(), 12, RoundingMode.HALF_EVEN);
                disposals.add(new Disposal(trade.id(), lot.txId(), take, allocated));
                cost = cost.subtract(allocated);
                realized = realized.subtract(allocated);
                left = left.subtract(take);
                if (take.compareTo(lot.quantity()) < 0) {
                    lots.addFirst(
                            new Lot(
                                    lot.txId(),
                                    lot.refId(),
                                    lot.date(),
                                    lot.quantity().subtract(take),
                                    lot.cost().subtract(allocated)));
                }
            }
        }
        return new Inventory(id, currency, quantity, cost, realized, List.copyOf(lots), disposals);
    }
}
