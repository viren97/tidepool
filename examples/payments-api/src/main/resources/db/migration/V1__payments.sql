CREATE TABLE payments (
    order_id   bigint PRIMARY KEY,
    amount     numeric(12, 2) NOT NULL,
    status     text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
