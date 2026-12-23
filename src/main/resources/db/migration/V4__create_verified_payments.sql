CREATE TABLE tomato.verified_payments (
    order_id uuid PRIMARY KEY REFERENCES tomato.orders(id),
    event_id varchar(128) NOT NULL UNIQUE CHECK (event_id ~ '^[A-Za-z0-9._:-]{1,128}$'),
    amount numeric(12, 2) NOT NULL CHECK (amount > 0 AND amount <= 9999999999.99),
    verified_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
