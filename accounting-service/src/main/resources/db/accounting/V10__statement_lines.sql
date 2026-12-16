CREATE TABLE statement_window (
    run_id bigint PRIMARY KEY REFERENCES statement_run,
    from_day date NOT NULL
);
CREATE TABLE statement_line (
    run_id bigint REFERENCES statement_window,
    line_id text,
    tx_id bigint NOT NULL,
    pos_id text NOT NULL,
    asset text NOT NULL,
    movement numeric NOT NULL,
    value_day date NOT NULL,
    PRIMARY KEY(run_id,line_id)
);
CREATE INDEX statement_line_tx ON statement_line(run_id,tx_id);
CREATE TABLE reconciliation_case (
    case_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id bigint NOT NULL REFERENCES statement_run,
    tx_id bigint,
    pos_id text NOT NULL,
    problem text NOT NULL,
    internal numeric,
    external numeric,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE case_action (
    action_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id bigint REFERENCES reconciliation_case,
    actor text NOT NULL, owner_name text NOT NULL, note text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE VIEW reconciliation_queue AS
SELECT c.*,r.as_of,r.pko_code,a.owner_name,a.note,
    (SELECT min(n.run_id) FROM statement_run n
      WHERE n.run_id>c.run_id AND n.pko_code=r.pko_code AND n.as_of=r.as_of
        AND NOT EXISTS(SELECT FROM reconciliation_case x WHERE x.run_id=n.run_id)
        AND NOT EXISTS(SELECT FROM statement_difference d WHERE d.run_id=n.run_id)
        AND (c.tx_id IS NULL OR EXISTS(SELECT FROM statement_window w WHERE w.run_id=n.run_id))) AS cleared_by
FROM reconciliation_case c JOIN statement_run r USING(run_id)
LEFT JOIN LATERAL (SELECT owner_name,note FROM case_action WHERE case_id=c.case_id
                   ORDER BY action_id DESC LIMIT 1) a ON true;
CREATE TRIGGER immutable_window BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_window
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE TRIGGER immutable_line BEFORE UPDATE OR DELETE OR TRUNCATE ON statement_line
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE TRIGGER immutable_case BEFORE UPDATE OR DELETE OR TRUNCATE ON reconciliation_case
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
CREATE TRIGGER immutable_action BEFORE UPDATE OR DELETE OR TRUNCATE ON case_action
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_journal_mutation();
