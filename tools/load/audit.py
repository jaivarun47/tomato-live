"""Read-only evidence from a dedicated Compose qualification project."""

import json
import re
import subprocess
from urllib.parse import urlsplit
from uuid import UUID


class Audit:
    def __init__(self, project, context, base_url):
        self.prefix = ["docker", "--context", context]
        self.project = project
        if not re.fullmatch(r"tomato-phase9-[a-z0-9][a-z0-9-]*", project):
            raise ValueError("Use a dedicated tomato-phase9-* Compose project.")
        address = urlsplit(base_url)
        bindings = self.run("port", self.container("app"), "8080/tcp").splitlines()
        if address.hostname not in ("localhost", "127.0.0.1") or bindings != [f"127.0.0.1:{address.port}"]:
            raise ValueError("Base URL must match the dedicated project's loopback binding.")
        if self.run("exec", self.container("app"), "printenv", "TOMATO_SUPPORT_AI_ENABLED").strip() != "false":
            raise ValueError("The dedicated project must explicitly disable external inference.")

    def container(self, service):
        return f"{self.project}-{service}-1"

    def run(self, *args, sql=None):
        result = subprocess.run([*self.prefix, *args], input=sql, text=True, capture_output=True, timeout=15)
        if result.returncode:
            raise RuntimeError(f"Dedicated project command failed ({args[0]}, exit {result.returncode}).")
        return result.stdout.strip()

    def query(self, sql):
        return json.loads(self.run(
            "exec", "-i", self.container("postgres"), "psql", "-X", "-qAt", "-U", "tomato", "-d", "tomato",
            "-v", "ON_ERROR_STOP=1", sql=f"BEGIN READ ONLY;\n{sql.strip().removesuffix(';')};\nCOMMIT;\n",
        ))

    @staticmethod
    def ids(ids):
        return ",".join(f"'{UUID(value)}'" for value in ids)

    def pickups(self, restaurants):
        return self.query(f"""
            SELECT coalesce(json_object_agg(id, json_build_array(latitude, longitude)), '{{}}')
            FROM tomato.actors WHERE id IN ({self.ids(restaurants)})
        """)

    def sample(self, riders):
        return self.query(f"""
            WITH occupancy AS (
                SELECT r.capacity, count(f.id) AS used
                FROM tomato.actors r
                LEFT JOIN tomato.dispatch_offers f ON f.rider_id = r.id
                    AND (f.status = 'ACCEPTED'
                        OR (f.status = 'PENDING' AND f.expires_at > statement_timestamp()))
                WHERE r.id IN ({self.ids(riders)})
                GROUP BY r.id, r.capacity
            )
            SELECT json_build_object('max_occupied', coalesce(max(used), 0),
                'violations', count(*) FILTER (WHERE used > capacity)) FROM occupancy
        """)

    def final(self, customers, riders):
        return self.query(f"""
            WITH orders AS (
                SELECT id, status, idempotency_key, customer_id FROM tomato.orders
                WHERE customer_id IN ({self.ids(customers)})
            ), offers AS (
                SELECT f.* FROM tomato.dispatch_offers f JOIN orders o ON f.order_id = o.id
            ), edges AS (
                SELECT rider_id, created_at AS at, 1 AS delta FROM offers
                UNION ALL
                SELECT rider_id, CASE WHEN status = 'COMPLETED' THEN resolved_at ELSE expires_at END, -1
                FROM offers WHERE status <> 'ACCEPTED'
            ), totals AS (
                SELECT rider_id, sum(sum(delta)) OVER (PARTITION BY rider_id ORDER BY at) AS used
                FROM edges GROUP BY rider_id, at
            ), per_order AS (
                SELECT o.id, min(f.created_at) AS first_offer, min(f.accepted_at) AS assigned,
                    min(f.resolved_at) FILTER (WHERE f.status = 'COMPLETED') AS delivered,
                    count(f.accepted_at) AS acceptances
                FROM orders o LEFT JOIN offers f ON f.order_id = o.id GROUP BY o.id
            )
            SELECT json_build_object(
                'orders', (SELECT count(*) FROM orders),
                'status', (SELECT coalesce(json_object_agg(status, n), '{{}}') FROM (
                    SELECT status, count(*) AS n FROM orders GROUP BY status) c),
                'verified_payments', (SELECT count(*) FROM tomato.verified_payments p JOIN orders o ON p.order_id = o.id),
                'duplicate_order_keys', (SELECT count(*) FROM (
                    SELECT 1 FROM orders GROUP BY customer_id, idempotency_key HAVING count(*) > 1) d),
                'duplicate_payments', (SELECT count(*) FROM (
                    SELECT p.order_id FROM tomato.verified_payments p JOIN orders o ON p.order_id = o.id
                    GROUP BY p.order_id HAVING count(*) > 1) d),
                'duplicate_assignments', (SELECT count(*) FROM per_order WHERE acceptances > 1),
                'completed_assignments', (SELECT count(*) FROM offers WHERE status = 'COMPLETED'),
                'peak_historical_occupancy', (SELECT coalesce(max(used), 0) FROM totals),
                'historical_capacity_violations', (SELECT count(*) FROM totals t JOIN tomato.actors r ON r.id = t.rider_id
                        WHERE t.used > r.capacity),
                'offers_created', (SELECT count(*) FROM offers),
                'offers_expired', (SELECT count(*) FROM offers WHERE status = 'EXPIRED'
                       OR (status = 'PENDING' AND expires_at <= statement_timestamp())),
                'open_offers', (SELECT count(*) FROM offers WHERE status = 'PENDING' AND expires_at > statement_timestamp()),
                'outstanding_jobs', (SELECT count(*) FROM tomato.dispatch_jobs j JOIN orders o ON j.order_id = o.id),
                'occupancy', (SELECT count(*) FROM tomato.dispatch_offers f WHERE f.rider_id IN ({self.ids(riders)})
                        AND (f.status = 'ACCEPTED' OR (f.status = 'PENDING' AND f.expires_at > statement_timestamp()))),
                'timeline', (SELECT coalesce(json_object_agg(id, json_build_array(first_offer, assigned, delivered)), '{{}}')
                        FROM per_order))
        """)

    def resources(self):
        rows = self.run("stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",
                        *(self.container(service) for service in ("app", "postgres", "redis")))
        return rows.splitlines()
