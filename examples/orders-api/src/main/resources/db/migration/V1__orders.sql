CREATE TABLE orders (
    id         bigserial PRIMARY KEY,
    item       text NOT NULL,
    amount     numeric(12, 2) NOT NULL,
    status     text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
