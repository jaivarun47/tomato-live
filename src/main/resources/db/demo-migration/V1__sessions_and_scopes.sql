CREATE TABLE tomato_demo.demo_sessions (
    id uuid PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    CHECK (expires_at > created_at)
);

CREATE INDEX demo_sessions_expiry_idx ON tomato_demo.demo_sessions(expires_at);

CREATE TABLE tomato_demo.execution_scopes (
    id uuid PRIMARY KEY,
    session_id uuid NOT NULL UNIQUE REFERENCES tomato_demo.demo_sessions(id)
);

-- Serialize admission across instances, including when there are no sessions yet.
CREATE TABLE tomato_demo.admission (
    singleton boolean PRIMARY KEY CHECK (singleton)
);
INSERT INTO tomato_demo.admission VALUES (true);
