CREATE TABLE tomato.dispatch_jobs (
    order_id uuid PRIMARY KEY REFERENCES tomato.orders(id),
    ready_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    due_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    retry_round bigint NOT NULL DEFAULT 1 CHECK (retry_round > 0)
);

CREATE INDEX dispatch_jobs_due_idx ON tomato.dispatch_jobs (due_at, order_id);

CREATE TABLE tomato.dispatch_offers (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES tomato.orders(id),
    rider_id uuid NOT NULL REFERENCES tomato.actors(id),
    retry_round bigint NOT NULL CHECK (retry_round > 0),
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'EXPIRED', 'ACCEPTED', 'COMPLETED')),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    accepted_at timestamptz,
    resolved_at timestamptz,
    UNIQUE (order_id, retry_round, rider_id),
    CHECK ((status IN ('ACCEPTED', 'COMPLETED')) = (accepted_at IS NOT NULL)),
    CHECK ((status IN ('EXPIRED', 'COMPLETED')) = (resolved_at IS NOT NULL)),
    CHECK (accepted_at IS NULL OR (accepted_at >= created_at AND accepted_at < expires_at)),
    CHECK (status <> 'EXPIRED' OR resolved_at >= expires_at),
    CHECK (status <> 'COMPLETED' OR resolved_at >= accepted_at)
);

CREATE UNIQUE INDEX dispatch_offers_one_current_order_idx ON tomato.dispatch_offers (order_id)
    WHERE status IN ('PENDING', 'ACCEPTED', 'COMPLETED');

CREATE INDEX dispatch_offers_rider_open_idx ON tomato.dispatch_offers (rider_id, status, expires_at)
    WHERE status IN ('PENDING', 'ACCEPTED');

INSERT INTO tomato.dispatch_jobs (order_id, ready_at)
SELECT id, updated_at FROM tomato.orders WHERE status = 'READY';
