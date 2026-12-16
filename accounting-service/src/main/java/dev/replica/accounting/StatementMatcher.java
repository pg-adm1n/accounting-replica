package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import dev.replica.common.BookScope;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/positions/cases")
class StatementMatcher {
    private final JdbcTemplate db;
    private final Clock clock;

    StatementMatcher(JdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    record Line(
            String lineId,
            long txId,
            String posId,
            String asset,
            BigDecimal movement,
            LocalDate valueDate) {}

    record Issue(
            long txId, String posId, String problem, BigDecimal internal, BigDecimal external) {}

    record Assignment(long caseId, String owner, String note) {}

    private LocalDate start(String pko, LocalDate day) {
        return db.queryForObject(
                """
                SELECT coalesce(max(as_of)+1,DATE '2000-01-01') FROM active_snapshot
                JOIN period_close USING(snapshot_id) WHERE pko_code=? AND as_of<?
                """,
                LocalDate.class,
                pko,
                day);
    }

    List<Issue> capture(long run, String pko, LocalDate day, List<Line> lines) {
        db.update(
                """
                INSERT INTO reconciliation_case(run_id,pos_id,problem,internal,external)
                SELECT run_id,pos_id,'BALANCE',internal,external FROM statement_difference WHERE run_id=?
                """,
                run);
        if (lines == null) {
            if (db.queryForObject(
                    """
                    SELECT EXISTS(SELECT FROM statement_run JOIN statement_window USING(run_id)
                    WHERE pko_code=? AND as_of=?)
                    """,
                    Boolean.class,
                    pko,
                    day)) throw rejected("Detailed statement required for this cutoff");
            return List.of();
        }
        db.update("INSERT INTO statement_window VALUES(?,?)", run, start(pko, day));
        for (var line : lines) {
            if (line == null
                    || line.txId() <= 0
                    || line.lineId() == null
                    || line.lineId().isBlank()
                    || line.asset() == null
                    || line.posId() == null
                    || line.valueDate() == null
                    || line.movement() == null
                    || line.movement().signum() == 0
                    || line.movement().stripTrailingZeros().scale() > 12
                    || line.movement().abs().compareTo(new BigDecimal("1e17")) >= 0)
                throw rejected("Invalid statement line");
            if (db.update(
                            "INSERT INTO statement_line VALUES(?,?,?,?,?,?,?) ON CONFLICT DO"
                                + " NOTHING",
                            run,
                            line.lineId(),
                            line.txId(),
                            line.posId(),
                            line.asset(),
                            line.movement(),
                            line.valueDate())
                    == 0) throw rejected("Duplicate external line");
        }
        var issues = match(run);
        for (var i : issues)
            db.update(
                    """
                    INSERT INTO reconciliation_case(run_id,tx_id,pos_id,problem,internal,external)
                    VALUES(?,?,?,?,?,?)
                    """,
                    run,
                    i.txId(),
                    i.posId(),
                    i.problem(),
                    i.internal(),
                    i.external());
        return issues;
    }

    void verify(long run, String pko, LocalDate day) {
        var window =
                db.queryForList(
                        "SELECT from_day FROM statement_window WHERE run_id=?",
                        LocalDate.class,
                        run);
        if (!window.isEmpty()
                && (!window.getFirst().equals(start(pko, day)) || !match(run).isEmpty()))
            throw rejected("Statement detail changed, resubmit");
    }

    // Multiple external lines can cover one journal line, but opposite signs cannot net away.
    private List<Issue> match(long run) {
        return db.query(
                """
                WITH internal AS (
                    SELECT t.tx_id,p.pos_id,p.asset,t.actual_delta AS amount,v.effective
                    FROM statement_run r JOIN statement_window w USING(run_id)
                    JOIN booking_tx t ON t.pko_code=r.pko_code AND t.booking_date BETWEEN w.from_day AND r.as_of
                    JOIN position p ON t.pos_id=p.pos_id
                    JOIN value_movement v ON v.tx_id=t.tx_id
                    WHERE r.run_id=? AND p.pos_type IN ('BANK_CASH','CUSTODY_SECURITIES')
                ), external AS (
                    SELECT tx_id,pos_id,asset,value_day,sum(movement) AS amount,sum(abs(movement)) AS gross
                    FROM statement_line WHERE run_id=? GROUP BY tx_id,pos_id,asset,value_day
                )
                SELECT coalesce(i.tx_id,e.tx_id),coalesce(i.pos_id,e.pos_id),
                    CASE WHEN i.tx_id IS NULL THEN 'EXTERNAL_ONLY'
                         WHEN e.tx_id IS NULL THEN 'INTERNAL_ONLY'
                         WHEN i.effective<>e.value_day THEN 'VALUE_DATE' ELSE 'AMOUNT' END,
                    i.amount,e.amount
                FROM internal i FULL JOIN external e ON i.tx_id=e.tx_id AND i.pos_id=e.pos_id AND i.asset=e.asset
                WHERE i.amount IS DISTINCT FROM e.amount OR i.effective<>e.value_day OR e.gross<>abs(i.amount)
                   OR (SELECT count(DISTINCT value_day) FROM statement_line l WHERE l.run_id=? AND l.tx_id=e.tx_id)>1
                ORDER BY 1,2
                """,
                (rs, i) ->
                        new Issue(
                                rs.getLong(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getBigDecimal(4),
                                rs.getBigDecimal(5)),
                run,
                run,
                run);
    }

    @GetMapping
    List<Map<String, Object>> cases(@RequestParam long runId) {
        return db.queryForList(
                """
                SELECT *,greatest(0,?::date-as_of) AS age_days FROM reconciliation_queue
                WHERE run_id=? ORDER BY case_id
                """,
                LocalDate.now(clock),
                runId);
    }

    @PostMapping("/assign")
    @Transactional
    public Assignment assign(@RequestBody Assignment action) {
        if (action.owner() == null
                || action.owner().isBlank()
                || action.note() == null
                || action.note().isBlank()) throw rejected("Owner and note required");
        db.queryForList("SELECT pg_advisory_xact_lock(9182,1)");
        if (db.update(
                        """
                        INSERT INTO case_action(case_id,actor,owner_name,note)
                        SELECT case_id,?,?,? FROM reconciliation_queue WHERE case_id=? AND cleared_by IS NULL
                        """,
                        BookScope.actor(),
                        action.owner(),
                        action.note(),
                        action.caseId())
                != 1) throw rejected("Open case required");
        return action;
    }
}
