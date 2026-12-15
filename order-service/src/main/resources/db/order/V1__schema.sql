CREATE SEQUENCE order_no;

-- DOC: the single source of every booking.
CREATE TABLE orders (
    order_id          TEXT PRIMARY KEY,
    biz_type          TEXT NOT NULL,
    client_account_id TEXT NOT NULL,
    amounts           JSONB NOT NULL,           -- {"PRINCIPAL": 2000.00, "FEE": 15.00}
    status            TEXT NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
