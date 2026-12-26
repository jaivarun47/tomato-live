CREATE TABLE tomato_demo.actors (
    id uuid PRIMARY KEY,
    scope_id uuid NOT NULL REFERENCES tomato_demo.execution_scopes(id),
    role varchar(16) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER')),
    capacity integer,
    latitude double precision,
    longitude double precision,
    UNIQUE (scope_id, id),
    CHECK ((role = 'RIDER' AND capacity IS NOT NULL AND capacity BETWEEN 1 AND 4)
        OR (role <> 'RIDER' AND capacity IS NULL)),
    CHECK ((role IN ('RESTAURANT', 'RIDER') AND latitude IS NOT NULL AND longitude IS NOT NULL
            AND latitude BETWEEN -85.05112878 AND 85.05112878 AND longitude BETWEEN -180 AND 180)
        OR (role = 'CUSTOMER' AND latitude IS NULL AND longitude IS NULL))
);

CREATE TABLE tomato_demo.orders (
    id uuid PRIMARY KEY,
    scope_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    restaurant_id uuid NOT NULL,
    total numeric(12, 2) NOT NULL CHECK (total > 0),
    delivery_lat numeric(10, 8) NOT NULL CHECK (delivery_lat BETWEEN -90 AND 90),
    delivery_lng numeric(11, 8) NOT NULL CHECK (delivery_lng BETWEEN -180 AND 180),
    status varchar(16) NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    idempotency_key varchar(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._~-]{1,128}$'),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (updated_at >= created_at),
    UNIQUE (scope_id, id),
    UNIQUE (customer_id, idempotency_key),
    FOREIGN KEY (scope_id, customer_id) REFERENCES tomato_demo.actors(scope_id, id),
    FOREIGN KEY (scope_id, restaurant_id) REFERENCES tomato_demo.actors(scope_id, id)
);

CREATE TABLE tomato_demo.verified_payments (
    order_id uuid PRIMARY KEY,
    scope_id uuid NOT NULL,
    event_id varchar(128) NOT NULL UNIQUE CHECK (event_id ~ '^[A-Za-z0-9._:-]{1,128}$'),
    amount numeric(12, 2) NOT NULL CHECK (amount > 0),
    verified_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (scope_id, order_id) REFERENCES tomato_demo.orders(scope_id, id)
);

CREATE TABLE tomato_demo.dispatch_jobs (
    order_id uuid PRIMARY KEY,
    scope_id uuid NOT NULL,
    ready_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    due_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    retry_round bigint NOT NULL DEFAULT 1 CHECK (retry_round > 0),
    FOREIGN KEY (scope_id, order_id) REFERENCES tomato_demo.orders(scope_id, id)
);
CREATE INDEX demo_dispatch_jobs_due_idx ON tomato_demo.dispatch_jobs (due_at, order_id);

CREATE TABLE tomato_demo.dispatch_offers (
    id uuid PRIMARY KEY,
    scope_id uuid NOT NULL,
    order_id uuid NOT NULL,
    rider_id uuid NOT NULL,
    retry_round bigint NOT NULL CHECK (retry_round > 0),
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'EXPIRED', 'ACCEPTED', 'COMPLETED')),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    accepted_at timestamptz,
    resolved_at timestamptz,
    UNIQUE (order_id, retry_round, rider_id),
    FOREIGN KEY (scope_id, order_id) REFERENCES tomato_demo.orders(scope_id, id),
    FOREIGN KEY (scope_id, rider_id) REFERENCES tomato_demo.actors(scope_id, id),
    CHECK ((status IN ('ACCEPTED', 'COMPLETED')) = (accepted_at IS NOT NULL)),
    CHECK ((status IN ('EXPIRED', 'COMPLETED')) = (resolved_at IS NOT NULL)),
    CHECK (accepted_at IS NULL OR (accepted_at >= created_at AND accepted_at < expires_at)),
    CHECK (status <> 'EXPIRED' OR resolved_at >= expires_at),
    CHECK (status <> 'COMPLETED' OR resolved_at >= accepted_at)
);
CREATE UNIQUE INDEX demo_dispatch_one_current_order_idx ON tomato_demo.dispatch_offers(order_id)
    WHERE status IN ('PENDING', 'ACCEPTED', 'COMPLETED');
CREATE INDEX demo_dispatch_rider_open_idx ON tomato_demo.dispatch_offers(rider_id, status, expires_at)
    WHERE status IN ('PENDING', 'ACCEPTED');
