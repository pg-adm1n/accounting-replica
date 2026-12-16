package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import static java.math.BigDecimal.ZERO;
import static java.math.RoundingMode.HALF_EVEN;

import dev.replica.common.BookScope;
import dev.replica.common.PositionBatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/positions")
class PeriodControl {
    private final JdbcTemplate db;
    private final BookEngine engine;
    private final AccountingController accounting;
    private final PositionReports reports;
    private final JsonMapper json;
    private final StatementMatcher matcher;
    private final PeriodPostings postings;

    PeriodControl(
            JdbcTemplate db,
            BookEngine engine,
            AccountingController accounting,
            PositionReports reports,
            JsonMapper json,
            PeriodPostings postings,
            StatementMatcher matcher) {
        this.matcher = matcher;
        this.postings = postings;
        this.db = db;
        this.engine = engine;
        this.accounting = accounting;
        this.reports = reports;
        this.json = json;
    }

    record Statement(
            String pko,
            LocalDate date,
            String source,
            Map<String, BigDecimal> balances,
            List<StatementMatcher.Line> lines) {}

    record Run(
            long id,
            List<PositionReports.Difference> differences,
            List<StatementMatcher.Issue> issues) {}

    record Close(long snapshotId, long runId, BigDecimal contractualFx, BigDecimal actualFx) {}

    private void lock() {
        db.queryForList("SELECT pg_advisory_xact_lock(9182,1)");
    }

    @PostMapping("/statements")
    @Transactional
    public Run statement(@RequestBody Statement request) {
        if (request.pko() == null
                || request.date() == null
                || request.source() == null
                || request.source().isBlank()
                || request.balances() == null
                || request.balances().containsValue(null)) throw rejected("Invalid statement");
        lock();
        var differences = reports.compare(request.pko(), request.date(), request.balances());
        long id =
                db.queryForObject(
                        """
                        INSERT INTO statement_run(pko_code,as_of,source,statement)
                        VALUES(?,?,?,?::jsonb) RETURNING run_id
                        """,
                        Long.class,
                        request.pko(),
                        request.date(),
                        request.source(),
                        json.writeValueAsString(request.balances()));
        for (var d : differences)
            db.update(
                    "INSERT INTO statement_difference VALUES(?,?,?,?)",
                    id,
                    d.posId(),
                    d.internal(),
                    d.external());
        return new Run(
                id,
                differences,
                matcher.capture(id, request.pko(), request.date(), request.lines()));
    }

    @GetMapping("/statements")
    List<Map<String, Object>> differences(@RequestParam long id) {
        return db.queryForList(
                "SELECT * FROM statement_difference WHERE run_id=? ORDER BY pos_id", id);
    }

    // Net the translated balances using the same rounding granularity as GL.
    private BigDecimal exposure(PositionBatch batch, boolean actual) {
        BigDecimal result = ZERO;
        for (var p : batch.positions()) {
            if (!"FX_CLEARING".equals(p.posType())) continue;
            var balance = actual ? p.actualBalance() : p.contractualBalance();
            if (balance.signum() != 0)
                result =
                        result.add(
                                balance.multiply(batch.usdRates().get(p.asset()))
                                        .setScale(2, HALF_EVEN));
        }
        return result;
    }

    @Transactional
    @PostMapping("/close")
    public Close close(@RequestParam long runId) {
        lock();
        var previous =
                db.query(
                        """
                        SELECT s.snapshot_id,coalesce(f.contractual,0),coalesce(f.actual,0)
                        FROM period_close c JOIN active_snapshot s USING(snapshot_id)
                        LEFT JOIN fx_adjustment f USING(snapshot_id) WHERE c.run_id=?
                        """,
                        (rs, i) ->
                                new Close(
                                        rs.getLong(1),
                                        runId,
                                        rs.getBigDecimal(2),
                                        rs.getBigDecimal(3)),
                        runId);
        if (!previous.isEmpty()) return previous.getFirst();
        var run =
                db
                        .query(
                                """
                                SELECT pko_code,as_of FROM statement_run r WHERE run_id=?
                                AND NOT EXISTS(SELECT FROM reconciliation_case c WHERE c.run_id=r.run_id)
                                AND NOT EXISTS(SELECT FROM statement_difference d WHERE d.run_id=r.run_id)
                                AND NOT EXISTS(SELECT FROM statement_run newer WHERE newer.pko_code=r.pko_code
                                  AND newer.as_of=r.as_of AND newer.run_id>r.run_id)
                                AND NOT EXISTS(SELECT FROM period_close c WHERE c.run_id=r.run_id)
                                """,
                                (rs, i) ->
                                        new Statement(
                                                rs.getString(1),
                                                rs.getObject(2, LocalDate.class),
                                                null,
                                                null,
                                                null),
                                runId)
                        .stream()
                        .findFirst()
                        .orElseThrow(() -> rejected("Latest clean unused statement required"));
        String pko = run.pko();
        LocalDate day = run.date();
        if (db.queryForObject(
                "SELECT EXISTS(SELECT FROM active_snapshot WHERE pko_code=? AND as_of>=?)",
                Boolean.class,
                pko,
                day)) throw rejected("Reopen existing cutoff before closing");
        Map<String, BigDecimal> balances = new java.util.TreeMap<>();
        db.query(
                "SELECT k,v::numeric FROM statement_run r,jsonb_each_text(r.statement) e(k,v) WHERE"
                        + " run_id=?",
                rs -> {
                    balances.put(rs.getString(1), rs.getBigDecimal(2));
                },
                runId);
        if (!reports.compare(pko, day, balances).isEmpty())
            throw rejected("Statement no longer reconciles");
        matcher.verify(runId, pko, day);
        postings.checkPreviousYear(pko, day);
        var entries = postings.apply(pko, day);
        var batch = accounting.batch(pko, day);
        BigDecimal contractual = exposure(batch, false), actual = exposure(batch, true);
        String key = null;
        if (contractual.signum() != 0 || actual.signum() != 0)
            key = engine.adjustFx(pko, day, contractual, actual);
        postings.yearEnd(entries, pko, day);
        long id = reports.freezeForClose(pko, day);
        postings.link(id, entries);
        if (key != null)
            db.update("INSERT INTO fx_adjustment VALUES(?,?,?,?)", id, key, contractual, actual);
        reports.publish(id, PositionReports.Method.FIFO);
        db.update(
                "INSERT INTO period_close(snapshot_id,run_id,actor) VALUES(?,?,?)",
                id,
                runId,
                BookScope.actor());
        return new Close(id, runId, contractual, actual);
    }

    record Request(long snapshotId, String reason) {}

    @PostMapping("/reopen-requests")
    @Transactional
    public long request(@RequestBody Request request) {
        if (BookScope.token() == null || request.reason() == null || request.reason().isBlank())
            throw rejected("Authenticated maker and reason required");
        lock();
        return db
                .queryForList(
                        """
                        INSERT INTO reopen_request(snapshot_id,maker,reason)
                        SELECT snapshot_id,?,? FROM active_snapshot WHERE snapshot_id=? RETURNING request_id
                        """,
                        Long.class,
                        BookScope.actor(),
                        request.reason(),
                        request.snapshotId())
                .stream()
                .findFirst()
                .orElseThrow(() -> rejected("Unknown or inactive cutoff"));
    }

    @PostMapping("/reopen")
    @Transactional
    public long reopen(@RequestParam long requestId) {
        if (BookScope.token() == null) throw rejected("Authentication required");
        lock();
        var snapshot =
                db
                        .queryForList(
                                """
                                INSERT INTO snapshot_reopen(snapshot_id,maker,checker,reason)
                                SELECT r.snapshot_id,r.maker,?,r.reason FROM reopen_request r JOIN active_snapshot s USING(snapshot_id)
                                WHERE r.request_id=? AND lower(r.maker)<>lower(?)
                                  AND NOT EXISTS(SELECT FROM active_snapshot x WHERE x.pko_code=s.pko_code AND x.as_of>s.as_of)
                                RETURNING snapshot_id
                                """,
                                Long.class,
                                BookScope.actor(),
                                requestId,
                                BookScope.actor())
                        .stream()
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        rejected(
                                                "Independent approval of latest active cutoff"
                                                        + " required"));
        db.query(
                """
                SELECT event_key,as_of FROM (
                    SELECT snapshot_id,event_key,sequence_no FROM period_posting
                    UNION ALL SELECT snapshot_id,event_key,0 FROM fx_adjustment
                ) entries JOIN position_snapshot USING(snapshot_id)
                WHERE snapshot_id=? AND event_key IS NOT NULL ORDER BY sequence_no DESC
                """,
                rs -> {
                    engine.undoPeriod(rs.getString(1), rs.getObject(2, LocalDate.class));
                },
                snapshot);
        return snapshot;
    }
}
