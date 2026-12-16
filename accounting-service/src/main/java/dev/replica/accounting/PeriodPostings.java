package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import static java.math.BigDecimal.ZERO;
import static java.math.RoundingMode.HALF_EVEN;

import dev.replica.common.BookScope;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@RestController
@RequestMapping("/positions")
class PeriodPostings {
    private final JdbcTemplate db;
    private final BookEngine engine;

    PeriodPostings(JdbcTemplate db, BookEngine engine) {
        this.db = db;
        this.engine = engine;
    }

    enum Kind {
        PERIODIC,
        DEFERRED,
        INTEREST
    }

    enum Basis {
        ACT_365,
        ACT_360,
        ACT_ACT
    }

    record Plan(
            String planId,
            String posId,
            Kind kind,
            LocalDate starts,
            LocalDate ends,
            Integer intervalMonths,
            BigDecimal fee,
            BigDecimal annualRate,
            Basis basis,
            String tradeRef) {}

    record Entry(
            String planId,
            String kind,
            LocalDate start,
            LocalDate end,
            String asset,
            String source,
            String destination,
            BigDecimal contractual,
            BigDecimal actual) {}

    record Posting(Entry entry, String key) {}

    record Cancel(String planId, LocalDate effective, String reason) {}

    private void lock() {
        db.queryForList("SELECT pg_advisory_xact_lock(9182,1)");
    }

    private void writable(String pko, LocalDate date) {
        if (db.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE pko_code=? AND as_of>=?)",
                Boolean.class,
                pko,
                date)) throw rejected("Position period already frozen");
    }

    @PostMapping("/plans")
    @Transactional
    public Plan add(@RequestBody Plan p) {
        if (p.planId() == null
                || p.planId().isBlank()
                || p.kind() == null
                || p.starts() == null
                || p.ends() == null
                || p.ends().isBefore(p.starts())
                || p.starts().getYear() < 2000
                || p.ends().getYear() > 9999) throw rejected("Invalid plan identity or dates");
        lock();
        String pko =
                db
                        .queryForList(
                                """
                                SELECT pko_code FROM position WHERE pos_id=? AND pos_type='CLIENT_CASH' AND asset='USD'
                                    AND state='ACTIVE'
                                """,
                                String.class,
                                p.posId())
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Active USD client position required"));
        writable(pko, p.starts());
        if (p.kind() == Kind.INTEREST) {
            if (p.fee() != null
                    || p.annualRate() == null
                    || p.annualRate().signum() <= 0
                    || p.annualRate().compareTo(BigDecimal.ONE) > 0
                    || p.annualRate().stripTrailingZeros().scale() > 12
                    || p.basis() == null
                    || p.intervalMonths() != null
                    || p.tradeRef() != null) throw rejected("Invalid deposit interest terms");
            if (db.queryForObject(
                    """
                    SELECT EXISTS(SELECT FROM cash_plan p LEFT JOIN plan_cancellation c USING(plan_id)
                    WHERE p.pos_id=? AND kind='INTEREST' AND p.starts<=?
                    AND least(p.ends,c.effective-1)>=? AND (c.effective IS NULL OR c.effective>p.starts))
                    """,
                    Boolean.class,
                    p.posId(),
                    p.ends(),
                    p.starts())) throw rejected("Overlapping interest plans");
        } else {
            if (p.fee() == null
                    || p.fee().signum() <= 0
                    || p.fee().stripTrailingZeros().scale() > 2
                    || p.fee().compareTo(new BigDecimal("1e17")) >= 0
                    || p.annualRate() != null
                    || p.basis() != null) throw rejected("Positive USD fee required");
            if (p.kind() == Kind.DEFERRED) {
                if (p.tradeRef() == null
                        || !p.starts().equals(p.ends())
                        || p.intervalMonths() != null
                        || !eligible(p.tradeRef(), p.posId(), p.starts()))
                    throw rejected(
                            "Deferred fee requires a settled uncharged trade and one later due"
                                    + " date");
            } else if (p.tradeRef() != null
                    || p.intervalMonths() == null
                    || !List.of(1, 3, 12).contains(p.intervalMonths()))
                throw rejected("Expected monthly, quarterly or annual fee");
        }
        if (db.update(
                        """
                        INSERT INTO cash_plan(plan_id,pos_id,kind,starts,ends,interval_months,fee,annual_rate,basis,trade_ref,actor)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                        """,
                        p.planId(),
                        p.posId(),
                        p.kind().name(),
                        p.starts(),
                        p.ends(),
                        p.intervalMonths(),
                        p.fee(),
                        p.annualRate(),
                        p.basis() == null ? null : p.basis().name(),
                        p.tradeRef(),
                        BookScope.actor())
                != 1) throw rejected("Duplicate plan or deferred trade");
        return p;
    }

    private boolean eligible(String ref, String pos, LocalDate due) {
        return db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM booking_tx t JOIN booking_event e USING(event_key)
                    WHERE t.ref_id=? AND t.pos_id=? AND t.event_status='BOOKED'
                    AND e.biz_type IN ('SEC_BUY','SEC_SELL','WIRE_OUT'))
                  AND NOT EXISTS(SELECT FROM booking_event e LEFT JOIN event_component c USING(event_key)
                      WHERE e.ref_id=? AND (e.event_status='REVERSED' OR c.book_kind='FEE'
                         OR (e.event_status='BOOKED' AND e.booking_date>=?)))
                  AND NOT EXISTS(SELECT FROM position_open_item WHERE ref_id=? AND remaining<>0)
                """,
                Boolean.class,
                ref,
                pos,
                ref,
                due,
                ref);
    }

    @PostMapping("/plans/cancel")
    @Transactional
    public Cancel cancel(@RequestBody Cancel c) {
        if (c.effective() == null || c.reason() == null || c.reason().isBlank())
            throw rejected("Effective date and reason required");
        lock();
        if (db.update(
                        """
                        INSERT INTO plan_cancellation SELECT plan_id,?,?,? FROM cash_plan p JOIN position h USING(pos_id)
                        WHERE plan_id=? AND ? BETWEEN starts AND ends
                          AND NOT EXISTS(SELECT FROM active_snapshot s WHERE s.pko_code=h.pko_code AND s.as_of>=?)
                        ON CONFLICT DO NOTHING
                        """,
                        c.effective(),
                        BookScope.actor(),
                        c.reason(),
                        c.planId(),
                        c.effective(),
                        c.effective())
                != 1) throw rejected("Unknown, frozen, expired or cancelled plan");
        return c;
    }

    @GetMapping("/plans")
    List<Map<String, Object>> plans(@RequestParam String posId) {
        return db.queryForList(
                """
                SELECT p.*,c.effective AS cancelled_from,c.reason FROM cash_plan p
                LEFT JOIN plan_cancellation c USING(plan_id) WHERE p.pos_id=? ORDER BY p.starts,p.plan_id
                """,
                posId);
    }

    @GetMapping("/period-postings")
    List<Map<String, Object>> postings(@RequestParam long snapshotId) {
        return db.queryForList(
                """
                SELECT p.*,r.snapshot_id IS NOT NULL AS reversed FROM period_posting p
                LEFT JOIN snapshot_reopen r USING(snapshot_id) WHERE p.snapshot_id=? ORDER BY sequence_no
                """,
                snapshotId);
    }

    private LocalDate following(LocalDate due) {
        return db.queryForObject("SELECT following_business_day(?)", LocalDate.class, due);
    }

    private record Due(
            String id,
            String pos,
            String kind,
            LocalDate start,
            LocalDate end,
            int months,
            BigDecimal fee,
            BigDecimal rate,
            String basis,
            String ref,
            LocalDate cancelled) {}

    private List<Due> due(String pko, LocalDate day) {
        return db.query(
                """
                SELECT p.plan_id,p.pos_id,p.kind,p.starts,p.ends,p.interval_months,p.fee,p.annual_rate,
                  p.basis,p.trade_ref,c.effective FROM cash_plan p JOIN position h USING(pos_id)
                LEFT JOIN plan_cancellation c USING(plan_id)
                WHERE h.pko_code=? AND p.starts<=? ORDER BY p.kind='INTEREST',p.plan_id
                """,
                (rs, i) ->
                        new Due(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getObject(4, LocalDate.class),
                                rs.getObject(5, LocalDate.class),
                                rs.getInt(6),
                                rs.getBigDecimal(7),
                                rs.getBigDecimal(8),
                                rs.getString(9),
                                rs.getString(10),
                                rs.getObject(11, LocalDate.class)),
                pko,
                day);
    }

    private String target(String pko, String type) {
        return db.queryForObject(
                "SELECT pos_id FROM position WHERE pko_code=? AND pos_type=? AND asset='USD' AND"
                    + " account_id<>'ACC_FEE_SEC'",
                String.class,
                pko,
                type);
    }

    void checkPreviousYear(String pko, LocalDate day) {
        LocalDate start = day.withDayOfYear(1);
        boolean overdue =
                db.queryForObject(
                        """
                        WITH cutoff AS (
                          SELECT coalesce(max(as_of),DATE '1999-12-31') AS last_close FROM active_snapshot
                          JOIN period_close USING(snapshot_id) WHERE pko_code=? AND as_of<?)
                        SELECT EXISTS(SELECT FROM cutoff,position h JOIN booking_tx t USING(pos_id)
                            WHERE h.pko_code=? AND t.booking_date< ? AND t.booking_date>last_close)
                          OR EXISTS(SELECT FROM cutoff,position h JOIN cash_plan p USING(pos_id)
                            LEFT JOIN plan_cancellation c USING(plan_id)
                            WHERE h.pko_code=? AND p.starts<? AND least(p.ends,c.effective-1)>last_close
                                AND (c.effective IS NULL OR c.effective>p.starts))
                          OR EXISTS(SELECT FROM position h JOIN booking_tx t USING(pos_id)
                            WHERE h.pko_code=? AND h.pos_type IN ('FEE_INCOME','INTEREST_EXPENSE','FX_PNL')
                              AND t.booking_date<? GROUP BY h.pos_id
                            HAVING sum(t.contractual_delta)<>0 OR sum(t.actual_delta)<>0)
                        """,
                        Boolean.class,
                        pko,
                        start,
                        pko,
                        start,
                        pko,
                        start,
                        pko,
                        start);
        if (overdue) throw rejected("Close prior year end before advancing");
    }

    boolean pending(String pos) {
        var last =
                db.queryForObject(
                        """
                        SELECT coalesce(max(as_of),DATE '1999-12-31') FROM active_snapshot s
                        JOIN position h USING(pko_code) WHERE h.pos_id=?
                        """,
                        LocalDate.class,
                        pos);
        return db.queryForObject(
                """
                SELECT EXISTS(SELECT FROM cash_plan p LEFT JOIN plan_cancellation c USING(plan_id)
                  WHERE p.pos_id=? AND (c.effective IS NULL OR c.effective>p.starts)
                    AND (CASE WHEN kind='INTEREST' THEN ends ELSE following_business_day(ends) END)>?
                    AND (c.effective IS NULL OR c.effective-1>?))
                """,
                Boolean.class,
                pos,
                last,
                last);
    }

    // Fee postings precede interest. A non-business due day rolls forward without drifting the next
    // anchor.
    List<Posting> apply(String pko, LocalDate day) {
        var entries = new ArrayList<Posting>();
        for (var plan : due(pko, day)) {
            LocalDate through =
                    db.queryForObject(
                            "SELECT max(end_day) FROM active_posting WHERE plan_id=?",
                            LocalDate.class,
                            plan.id());
            if (plan.kind().equals("INTEREST")) {
                LocalDate from = through == null ? plan.start() : through.plusDays(1);
                LocalDate end = plan.end().isBefore(day) ? plan.end() : day;
                if (plan.cancelled() != null && !plan.cancelled().isAfter(end))
                    end = plan.cancelled().minusDays(1);
                if (from.isAfter(end)) continue;
                var amount = interest(plan, from, end, day).negate();
                post(
                        entries,
                        pko,
                        day,
                        new Entry(
                                plan.id(),
                                plan.kind(),
                                from,
                                end,
                                "USD",
                                plan.pos(),
                                target(pko, "INTEREST_EXPENSE"),
                                amount,
                                amount));
                continue;
            }
            for (int index = 0; ; index++) {
                LocalDate anchor = plan.start().plusMonths((long) index * plan.months());
                if (anchor.isAfter(plan.end()) || anchor.isAfter(day)) break;
                if (through != null && !anchor.isAfter(through) && plan.months() == 0) break;
                LocalDate due = following(anchor);
                if (due.isAfter(day) || plan.cancelled() != null && !due.isBefore(plan.cancelled()))
                    break;
                if (through == null || due.isAfter(through)) {
                    if (plan.ref() != null && !eligible(plan.ref(), plan.pos(), due)) break;
                    post(
                            entries,
                            pko,
                            day,
                            new Entry(
                                    plan.id(),
                                    plan.kind(),
                                    anchor,
                                    due,
                                    "USD",
                                    plan.pos(),
                                    target(pko, "FEE_INCOME"),
                                    plan.fee(),
                                    plan.fee()));
                }
                if (plan.months() == 0) break;
            }
        }
        return entries;
    }

    // Simple interest on each day's closing deposit, including weekends. Round once per cutoff.
    private BigDecimal interest(Due plan, LocalDate from, LocalDate end, LocalDate cutoff) {
        var movements = new TreeMap<LocalDate, BigDecimal>();
        db.query(
                """
                SELECT greatest(effective,?) AS d,sum(actual_delta) FROM value_movement
                WHERE pos_id=? AND booking_date<=? AND effective<=? GROUP BY 1
                """,
                rs -> {
                    movements.put(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2));
                },
                from,
                plan.pos(),
                cutoff,
                end);
        BigDecimal balance = ZERO;
        var daysByBasis = new TreeMap<Integer, BigDecimal>();
        for (var day = from; !day.isAfter(end); day = day.plusDays(1)) {
            balance = balance.add(movements.getOrDefault(day, ZERO));
            int divisor =
                    switch (plan.basis()) {
                        case "ACT_360" -> 360;
                        case "ACT_365" -> 365;
                        default -> day.lengthOfYear();
                    };
            daysByBasis.merge(divisor, balance.negate().max(ZERO), BigDecimal::add);
        }
        BigDecimal total = ZERO;
        for (var part : daysByBasis.entrySet())
            total =
                    total.add(
                            part.getValue()
                                    .multiply(plan.rate())
                                    .divide(BigDecimal.valueOf(part.getKey()), 20, HALF_EVEN));
        return total.setScale(2, HALF_EVEN);
    }

    void yearEnd(List<Posting> postings, String pko, LocalDate day) {
        if (day.getDayOfYear() != day.lengthOfYear()) return;
        var closing =
                db.query(
                        """
                        SELECT p.asset,p.pos_id,r.pos_id,-sum(t.contractual_delta),-sum(t.actual_delta)
                        FROM position p JOIN booking_tx t ON t.pos_id=p.pos_id
                        LEFT JOIN position r ON r.asset=p.asset AND r.pko_code=p.pko_code AND r.pos_type='RETAINED_EARNINGS'
                        WHERE p.pko_code=? AND p.pos_type IN ('FEE_INCOME','INTEREST_EXPENSE','FX_PNL')
                          AND t.booking_date<=? GROUP BY p.asset,p.pos_id,r.pos_id
                        HAVING sum(t.contractual_delta)<>0 OR sum(t.actual_delta)<>0 ORDER BY p.pos_id
                        """,
                        (rs, i) ->
                                new Entry(
                                        null,
                                        "YEAR_END",
                                        LocalDate.of(day.getYear(), 1, 1),
                                        day,
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getBigDecimal(4),
                                        rs.getBigDecimal(5)),
                        pko,
                        day);
        for (var e : closing) post(postings, pko, day, e);
    }

    private void post(List<Posting> entries, String pko, LocalDate day, Entry entry) {
        if (entry.actual().abs().compareTo(new BigDecimal("1E17")) >= 0
                || entry.contractual().abs().compareTo(new BigDecimal("1E17")) >= 0)
            throw rejected("Period movement out of range");
        if (entry.destination() == null) throw rejected("Missing internal destination");
        String key =
                entry.contractual().signum() == 0 && entry.actual().signum() == 0
                        ? null
                        : engine.postPeriod(pko, day, entry);
        entries.add(new Posting(entry, key));
    }

    void link(long snapshot, List<Posting> entries) {
        int seq = 0;
        for (var item : entries) {
            var e = item.entry();
            db.update(
                    "INSERT INTO period_posting VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    snapshot,
                    ++seq,
                    e.planId(),
                    e.kind(),
                    e.start(),
                    e.end(),
                    e.asset(),
                    e.source(),
                    e.destination(),
                    e.contractual(),
                    e.actual(),
                    item.key());
        }
    }
}
