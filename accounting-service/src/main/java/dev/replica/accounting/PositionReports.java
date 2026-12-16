package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@RestController
@RequestMapping("/positions")
class PositionReports {
    private final JdbcTemplate db;
    private final AccountingController accounting;
    private final Clock clock;
    private final CostLedger costs;
    private final MarketData market;

    PositionReports(
            JdbcTemplate db,
            AccountingController accounting,
            Clock clock,
            CostLedger costs,
            MarketData market) {
        this.db = db;
        this.accounting = accounting;
        this.clock = clock;
        this.costs = costs;
        this.market = market;
    }

    @GetMapping("/books")
    List<Map<String, Object>> books() {
        return db.queryForList("SELECT * FROM pko ORDER BY pko_code");
    }

    @GetMapping("/events")
    List<Map<String, Object>> events(@RequestParam String refId) {
        return db.queryForList(
                """
                SELECT e.event_key,e.event_id,e.event_version,e.source,e.biz_type,e.event_status,e.booking_date,
                       e.trade_date,e.settlement_date,e.value_date,e.fee_schedule,e.actor,e.recorded_at,e.client_account_id,e.currency,e.depot_id,e.asset_id,e.counter_currency,e.due_date,
                       t.pko_code,t.tx_id
                FROM booking_event e JOIN effective_tx t ON e.event_key=t.effective_key WHERE e.ref_id=? ORDER BY t.tx_id
                """,
                refId);
    }

    @GetMapping("/net")
    List<Map<String, Object>> net(@RequestParam String refId, @RequestParam String pko) {
        accounting.requirePko(pko);
        return db.queryForList(
                """
                SELECT e.event_status,e.event_id,n.* FROM position_net n JOIN booking_event e USING(event_key)
                WHERE e.ref_id=? AND n.pko_code=? ORDER BY e.recorded_at,n.pos_id,n.book_kind
                """,
                refId,
                pko);
    }

    @GetMapping("/open-items")
    List<Map<String, Object>> items(
            @RequestParam(required = false) String refId,
            @RequestParam(required = false) LocalDate asOf,
            @RequestParam(defaultValue = "false") boolean includeClosed) {
        return db.queryForList(
                """
                SELECT *,CASE WHEN remaining=0 THEN 'CLOSED' WHEN due_date<? THEN 'OVERDUE' ELSE 'OPEN' END AS status
                FROM open_items_at(?) WHERE (ref_id=coalesce(?,ref_id)) AND (? OR remaining>0)
                ORDER BY ref_id,book_kind
                """,
                date(asOf),
                date(asOf),
                refId,
                includeClosed);
    }

    @GetMapping("/lots")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CostLedger.Inventory lots(
            @RequestParam String posId,
            @RequestParam(required = false) LocalDate asOf,
            @RequestParam(defaultValue = "FIFO") Method method) {
        return costs.inventory(posId, date(asOf), method == Method.AVERAGE);
    }

    enum Method {
        FIFO,
        AVERAGE
    }

    @PostMapping("/quotes")
    MarketData.Quote quote(@RequestBody MarketData.Quote quote) {
        return market.publish(quote);
    }

    @GetMapping("/valuation")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MarketData.Valuation valuation(
            @RequestParam String posId,
            @RequestParam LocalDate asOf,
            @RequestParam(defaultValue = "FIFO") Method method) {
        return market.value(posId, date(asOf), method == Method.AVERAGE);
    }

    /** Publish a whole frozen set atomically. If one price is missing, no rows survive. */
    @PostMapping("/valuations")
    @Transactional
    public List<Map<String, Object>> publish(
            @RequestParam long id, @RequestParam(defaultValue = "FIFO") Method method) {
        db.queryForList("SELECT pg_advisory_xact_lock_shared(9182,1)");
        if (!db.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE snapshot_id=?)",
                Boolean.class,
                id)) throw rejected("Unknown or reopened snapshot");
        var day =
                db
                        .queryForList(
                                "SELECT as_of FROM position_snapshot WHERE snapshot_id=? FOR"
                                        + " UPDATE",
                                LocalDate.class,
                                id)
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Unknown snapshot"));
        for (String pos :
                db.queryForList(
                        """
                        SELECT pos_id FROM position_pillar WHERE snapshot_id=? AND actual<>0 ORDER BY pos_id
                        """,
                        String.class,
                        id)) {
            var v = market.value(pos, day, method == Method.AVERAGE);
            db.update(
                    """
                    INSERT INTO position_valuation VALUES (?,?,?,?,?,?,?,?,?)
                    ON CONFLICT DO NOTHING
                    """,
                    id,
                    pos,
                    method.name(),
                    v.quote().price(),
                    v.quote().currency(),
                    v.fx().price(),
                    v.marketValueUsd(),
                    v.costUsd(),
                    v.unrealizedUsd());
        }
        return valuations(id, method);
    }

    @GetMapping("/valuations")
    List<Map<String, Object>> valuations(
            @RequestParam long id, @RequestParam(defaultValue = "FIFO") Method method) {
        return db.queryForList(
                """
                SELECT v.*,s.as_of,b.actual,q.source AS price_source,f.source AS fx_source
                FROM position_valuation v JOIN position_snapshot s USING(snapshot_id)
                JOIN position_pillar b USING(snapshot_id,pos_id) JOIN position p USING(pos_id)
                LEFT JOIN market_quote q ON q.asset=p.asset AND q.price_date=s.as_of
                LEFT JOIN market_quote f ON f.asset=v.price_currency AND f.price_date=s.as_of
                WHERE v.snapshot_id=? AND v.method=? ORDER BY v.pos_id
                """,
                id,
                method.name());
    }

    record Revaluation(
            String posId,
            LocalDate from,
            LocalDate to,
            BigDecimal openingUsd,
            BigDecimal movementAtClosingPriceUsd,
            BigDecimal priceEffectUsd,
            BigDecimal fxEffectUsd,
            BigDecimal closingUsd) {}

    @GetMapping("/revaluation")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Revaluation revalue(
            @RequestParam String posId, @RequestParam LocalDate from, @RequestParam LocalDate to) {
        if (!from.isBefore(date(to))) throw rejected("Expected two increasing valuation dates");
        var start = market.value(posId, from, false);
        var end = market.value(posId, to, false);
        if (!start.quote().currency().equals(end.quote().currency()))
            throw rejected("Quote currency changed");
        BigDecimal opening = start.balance();
        BigDecimal repriced =
                opening.multiply(end.quote().price())
                        .multiply(start.fx().price())
                        .setScale(2, java.math.RoundingMode.HALF_EVEN);
        BigDecimal translated =
                opening.multiply(end.quote().price())
                        .multiply(end.fx().price())
                        .setScale(2, java.math.RoundingMode.HALF_EVEN);
        BigDecimal priceEffect = repriced.subtract(start.marketValueUsd());
        BigDecimal fxEffect = translated.subtract(repriced);
        if (db.queryForObject(
                "SELECT asset_kind='CASH' FROM asset_master WHERE asset=?",
                Boolean.class,
                start.quote().asset())) {
            fxEffect = fxEffect.add(priceEffect);
            priceEffect = BigDecimal.ZERO;
        }
        return new Revaluation(
                posId,
                from,
                to,
                start.marketValueUsd(),
                end.marketValueUsd().subtract(translated),
                priceEffect,
                fxEffect,
                end.marketValueUsd());
    }

    private LocalDate date(LocalDate request) {
        LocalDate today = LocalDate.now(clock);
        if (request != null && request.isAfter(today)) throw rejected("Future cutoff");
        return request == null ? today : request;
    }

    @GetMapping("/turnover")
    List<Map<String, Object>> turnover(
            @RequestParam String pko,
            @RequestParam LocalDate from,
            @RequestParam LocalDate to,
            @RequestParam(required = false) String posId) {
        accounting.requirePko(pko);
        if (from.isAfter(date(to))) throw rejected("Invalid period");
        return db.queryForList(
                """
                WITH movements AS (
                  SELECT p.pos_id,p.asset,p.container_id,t.booking_date<? AS prior,basis,delta
                  FROM position p LEFT JOIN booking_tx t ON t.pos_id=p.pos_id AND t.booking_date<=?
                  CROSS JOIN LATERAL (VALUES ('CONTRACTUAL',t.contractual_delta),('ACTUAL',t.actual_delta)) v(basis,delta)
                  WHERE p.pko_code=? AND p.pos_id=coalesce(?,p.pos_id))
                SELECT pos_id,asset,container_id,basis,coalesce(sum(delta) FILTER(WHERE prior),0) AS opening,
                  coalesce(sum(delta) FILTER(WHERE NOT prior AND delta>0),0) AS debit,
                  coalesce(-sum(delta) FILTER(WHERE NOT prior AND delta<0),0) AS credit,
                  coalesce(sum(delta),0) AS closing
                FROM movements GROUP BY pos_id,asset,container_id,basis ORDER BY pos_id,basis
                """,
                from,
                to,
                pko,
                posId);
    }

    @GetMapping("/reconciliation")
    List<Map<String, Object>> differences(@RequestParam String pko) {
        accounting.requirePko(pko);
        return db.queryForList(
                """
                SELECT p.pos_id,p.asset,p.contractual_balance-coalesce(sum(t.contractual_delta),0) AS contractual_diff,
                    p.actual_balance-coalesce(sum(t.actual_delta),0) AS actual_diff
                FROM position p LEFT JOIN booking_tx t USING(pos_id)
                WHERE p.pko_code=? GROUP BY p.pos_id
                HAVING p.contractual_balance<>coalesce(sum(t.contractual_delta),0)
                    OR p.actual_balance<>coalesce(sum(t.actual_delta),0) ORDER BY p.pos_id
                """,
                pko);
    }

    record Difference(String posId, BigDecimal internal, BigDecimal external) {}

    @PostMapping("/reconciliation")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Difference> compare(
            @RequestParam String pko,
            @RequestParam LocalDate asOf,
            @RequestBody Map<String, BigDecimal> statement) {
        var expected = new TreeMap<>(statement);
        var result = new java.util.ArrayList<Difference>();
        for (var p : accounting.positions(pko, date(asOf))) {
            if (!List.of("BANK_CASH", "CUSTODY_SECURITIES").contains(p.posType())) continue;
            var external = expected.remove(p.posId());
            if (external == null
                    ? p.actualBalance().signum() != 0
                    : external.compareTo(p.actualBalance()) != 0) {
                result.add(new Difference(p.posId(), p.actualBalance(), external));
            }
        }
        expected.forEach((id, amount) -> result.add(new Difference(id, null, amount)));
        return result;
    }

    @PostMapping("/snapshots")
    @Transactional
    public long freeze(@RequestParam String pko, @RequestParam LocalDate asOf) {
        db.queryForList("SELECT pg_advisory_xact_lock(9182,1)");
        if (db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM cash_plan c JOIN position p USING(pos_id) WHERE p.pko_code=? AND starts<=?)
                AND NOT EXISTS(SELECT FROM active_snapshot WHERE pko_code=? AND as_of=?)
                """,
                Boolean.class,
                pko,
                asOf,
                pko,
                asOf)) throw rejected("Use close for managed cash plans");
        return freezeForClose(pko, asOf);
    }

    long freezeForClose(String pko, LocalDate asOf) {
        date(asOf);
        var existing =
                db.queryForList(
                        "SELECT snapshot_id FROM active_snapshot WHERE pko_code=? AND as_of=?",
                        Long.class,
                        pko,
                        asOf);
        if (!existing.isEmpty()) return existing.getFirst();
        if (db.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE pko_code=? AND as_of>?)",
                Boolean.class,
                pko,
                asOf)) throw rejected("Later cutoff already active");
        if (!differences(pko).isEmpty()) throw rejected("Position and journal differ");
        // A cash cutoff must also be convertible for the GL.
        var batch = accounting.batch(pko, asOf);
        long id =
                db.queryForObject(
                        """
                        INSERT INTO position_snapshot(pko_code,as_of) VALUES (?,?) RETURNING snapshot_id
                        """,
                        Long.class,
                        pko,
                        asOf);
        // The batch was read from the previous active pillar plus the intervening movements.
        db.batchUpdate(
                "INSERT INTO position_pillar VALUES(?,?,?,?)",
                batch.positions(),
                500,
                (ps, p) -> {
                    ps.setLong(1, id);
                    ps.setString(2, p.posId());
                    ps.setBigDecimal(3, p.contractualBalance());
                    ps.setBigDecimal(4, p.actualBalance());
                });
        if (!verifySnapshot(id).isEmpty()) throw rejected("Snapshot differs from full replay");
        return id;
    }

    @GetMapping("/snapshots/verify")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Map<String, Object>> verifySnapshot(@RequestParam long id) {
        if (!db.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE snapshot_id=?)",
                Boolean.class,
                id)) throw rejected("Active snapshot required");
        return db.queryForList(
                """
                SELECT p.pos_id,coalesce(b.contractual,0)-coalesce(sum(t.contractual_delta),0) AS contractual_diff,
                    coalesce(b.actual,0)-coalesce(sum(t.actual_delta),0) AS actual_diff
                FROM active_snapshot s JOIN position p ON p.pko_code=s.pko_code
                LEFT JOIN position_pillar b ON b.snapshot_id=s.snapshot_id AND b.pos_id=p.pos_id
                LEFT JOIN booking_tx t ON t.pos_id=p.pos_id AND t.booking_date<=s.as_of
                WHERE s.snapshot_id=? GROUP BY p.pos_id,b.contractual,b.actual
                HAVING coalesce(b.contractual,0)<>coalesce(sum(t.contractual_delta),0)
                    OR coalesce(b.actual,0)<>coalesce(sum(t.actual_delta),0)
                """,
                id);
    }

    @GetMapping("/snapshots")
    List<Map<String, Object>> snapshot(@RequestParam long id) {
        return db.queryForList(
                """
                SELECT s.*,p.pos_id,p.contractual,p.actual FROM position_snapshot s
                JOIN position_pillar p USING(snapshot_id) WHERE snapshot_id=? ORDER BY p.pos_id
                """,
                id);
    }
}
