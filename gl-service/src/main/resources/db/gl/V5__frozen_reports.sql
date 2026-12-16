CREATE TABLE frozen_report (
    report_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    balstru_id text NOT NULL,
    snapshot_id bigint NOT NULL,
    as_of date NOT NULL,
    payload text NOT NULL,
    actor text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (balstru_id,snapshot_id)
);
CREATE FUNCTION protect_frozen_report() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Published GL reports are immutable';
END $$;
CREATE TRIGGER immutable_report BEFORE UPDATE OR DELETE OR TRUNCATE ON frozen_report
    FOR EACH STATEMENT EXECUTE FUNCTION protect_frozen_report();
