package dev.replica.accounting;

import static dev.replica.accounting.BookEngine.rejected;

import dev.replica.common.BookScope;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** Queueing is explicit. Workers claim one job and post it in the same transaction. */
@RestController
@RequestMapping("/positions/close-jobs")
class CloseJobs {
    private static final Logger log = LoggerFactory.getLogger(CloseJobs.class);
    private final JdbcTemplate db;
    private final PeriodControl periods;
    private final BookScope scopes;
    private final TransactionTemplate tx;

    CloseJobs(JdbcTemplate db, PeriodControl periods, BookScope scopes, TransactionTemplate tx) {
        this.db = db;
        this.periods = periods;
        this.scopes = scopes;
        this.tx = tx;
    }

    @PostMapping
    Map<String, Object> queue(@RequestParam long runId) {
        db.update(
                """
                INSERT INTO close_job(run_id,requested_by)
                SELECT run_id,? FROM statement_run WHERE run_id=?
                ON CONFLICT(run_id) DO UPDATE SET status='QUEUED',failure=NULL WHERE close_job.status='FAILED'
                """,
                BookScope.actor(),
                runId);
        return job(runId);
    }

    @GetMapping
    Map<String, Object> job(@RequestParam long runId) {
        return db.queryForList("SELECT * FROM close_job WHERE run_id=?", runId).stream()
                .findFirst()
                .orElseThrow(() -> rejected("Unknown job"));
    }

    @PostMapping("/execute")
    Map<String, Object> execute(@RequestParam long runId) {
        try {
            tx.executeWithoutResult(
                    status -> {
                        if (db.update(
                                        """
                                        UPDATE close_job SET status='DONE',attempts=attempts+1,last_attempt=clock_timestamp()
                                        WHERE run_id=? AND status='QUEUED'
                                        """,
                                        runId)
                                == 0) return;
                        var close = periods.close(runId);
                        db.update(
                                "UPDATE close_job SET snapshot_id=? WHERE run_id=?",
                                close.snapshotId(),
                                runId);
                    });
        } catch (RuntimeException e) {
            String message =
                    e instanceof ResponseStatusException response
                            ? response.getReason()
                            : "Close failed";
            db.update(
                    """
                    UPDATE close_job SET status='FAILED',attempts=attempts+1,last_attempt=clock_timestamp(),failure=?
                    WHERE run_id=? AND status='QUEUED'
                    """,
                    message,
                    runId);
            throw e;
        }
        return job(runId);
    }

    @Scheduled(cron = "${accounting.close-cron:-}", zone = "${accounting.business-zone}")
    public void drain() {
        scopes.forEachBook(
                () -> {
                    List<Long> queued =
                            db.queryForList(
                                    """
                                    SELECT j.run_id FROM close_job j JOIN statement_run r USING(run_id)
                                    WHERE status='QUEUED' ORDER BY r.as_of,j.run_id
                                    """,
                                    Long.class);
                    for (long id : queued) {
                        try {
                            execute(id);
                        } catch (RuntimeException e) {
                            log.warn("Close failed for scope {} run {}", BookScope.scope(), id, e);
                        }
                    }
                });
    }
}
