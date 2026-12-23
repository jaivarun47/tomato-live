CREATE TABLE tomato.orders (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES tomato.actors(id),
    restaurant_id uuid NOT NULL REFERENCES tomato.actors(id),
    total numeric(12, 2) NOT NULL CHECK (total > 0 AND total <= 9999999999.99),
    delivery_lat numeric(10, 8) NOT NULL CHECK (delivery_lat BETWEEN -90 AND 90),
    delivery_lng numeric(11, 8) NOT NULL CHECK (delivery_lng BETWEEN -180 AND 180),
    status varchar(16) NOT NULL CHECK (status IN (
        'PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'
    )),
    idempotency_key varchar(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._~-]{1,128}$'),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT orders_customer_idempotency_unique UNIQUE (customer_id, idempotency_key),
    CONSTRAINT orders_timestamp_order CHECK (updated_at >= created_at)
);

CREATE INDEX orders_restaurant_idx ON tomato.orders (restaurant_id);
