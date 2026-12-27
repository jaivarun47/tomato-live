CREATE TABLE tomato_demo.simulation_runs (
    id uuid PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES tomato_demo.demo_sessions(id),
    request_id uuid NOT NULL,
    profile varchar(16) NOT NULL CHECK (profile IN ('SMOKE', 'G2', 'EVALUATION', 'STRESS')),
    ai_requested boolean NOT NULL,
    state varchar(16) NOT NULL CHECK (state IN
        ('QUEUED', 'RUNNING', 'CANCELLING', 'FINALIZING', 'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED')),
    terminal_state varchar(16) CHECK (terminal_state IN ('COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED')),
    reason varchar(40),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    started_at timestamptz,
    finished_at timestamptz,
    deadline timestamptz NOT NULL,
    worker_id uuid,
    lease_until timestamptz,
    progress jsonb,
    report jsonb,
    cleaned_at timestamptz,
    cleanup_attempts integer NOT NULL DEFAULT 0,
    cleanup_after timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (session_id, request_id),
    UNIQUE (id, session_id),
    CHECK (cleaned_at IS NULL OR (report IS NOT NULL AND finished_at IS NOT NULL))
);

-- An unverified cleanup retains the slot. No new workload can accumulate behind a broken cleanup.
CREATE UNIQUE INDEX simulation_one_active ON tomato_demo.simulation_runs ((true)) WHERE cleaned_at IS NULL;

ALTER TABLE tomato_demo.demo_sessions ADD COLUMN ai_requested boolean NOT NULL DEFAULT true;
ALTER TABLE tomato_demo.execution_scopes
    DROP CONSTRAINT execution_scopes_session_id_key,
    ADD COLUMN simulation_run_id uuid,
    ADD COLUMN order_limit integer NOT NULL DEFAULT 32,
    ADD FOREIGN KEY (simulation_run_id, session_id) REFERENCES tomato_demo.simulation_runs(id, session_id),
    ADD CHECK ((simulation_run_id IS NULL AND order_limit = 32)
        OR (simulation_run_id IS NOT NULL AND simulation_run_id = id AND order_limit BETWEEN 1 AND 300));

CREATE UNIQUE INDEX execution_one_manual_scope ON tomato_demo.execution_scopes (session_id)
    WHERE simulation_run_id IS NULL;
