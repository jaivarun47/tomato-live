"""Bounded SSE observers and workload telemetry."""

import asyncio
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import datetime, timezone
import http.client
import json
import math
import re
from threading import Lock, local
import time


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def distribution(seconds):
    values = sorted(seconds)
    if not values:
        return {"count": 0}
    return {"count": len(values), **{
        name: round(1000 * values[math.ceil(len(values) * fraction) - 1], 2)
        for name, fraction in (("p50_ms", .50), ("p95_ms", .95), ("p99_ms", .99), ("max_ms", 1))
    }}


class CheckFailed(RuntimeError):
    """Message is a programmer-defined label, safe for the report."""


class Http:
    def __init__(self, address, workers, timeout):
        self.address = address
        self.io = ThreadPoolExecutor(max_workers=workers, thread_name_prefix="http")
        self.timeout = timeout
        self.worker = local()
        self.connections = []
        self.results = Counter()
        self.failures = Counter()
        self.times = defaultdict(list)

    def connect(self, timeout):
        cls = http.client.HTTPSConnection if self.address.scheme == "https" else http.client.HTTPConnection
        return cls(self.address.hostname, self.address.port, timeout=timeout)

    def path(self, path):
        return self.address.path.rstrip("/") + path

    def send(self, method, path, token, body, headers):
        conn = getattr(self.worker, "connection", None)
        if conn is None:
            conn = self.connect(self.timeout)
            self.worker.connection = conn
            self.connections.append(conn)
        headers = dict(headers)
        if token:
            headers["Authorization"] = "Bearer " + token
        if body is not None:
            headers["Content-Type"] = "application/json"
        started = time.monotonic()
        try:
            conn.request(method, self.path(path), body=body, headers=headers)
            with conn.getresponse() as response:
                raw = response.read(512_001)
            if len(raw) > 512_000:
                raise ValueError("oversized body")
            return response.status, json.loads(raw) if raw else None, time.monotonic() - started
        except (OSError, ValueError, http.client.HTTPException):
            conn.close()
            raise

    async def request(self, operation, method, path, token=None, body=None, expected=(200,), headers=None):
        if body is not None and not isinstance(body, bytes):
            body = json.dumps(body, separators=(",", ":")).encode()
        try:
            status, value, elapsed = await asyncio.get_running_loop().run_in_executor(
                self.io, self.send, method, path, token, body, headers or {},
            )
        except (OSError, ValueError, http.client.HTTPException) as error:
            self.failures[f"{operation}:{type(error).__name__}"] += 1
            raise CheckFailed(f"{operation}: HTTP transport or decoding failure") from None
        self.results[f"{operation}:{status}"] += 1
        self.times[operation].append(elapsed)
        if status not in expected:
            code = value.get("code") if isinstance(value, dict) else None
            code = code if isinstance(code, str) and re.fullmatch("[A-Z0-9_]{1,64}", code) else "OTHER"
            self.failures[f"{operation}:{status}:{code}"] += 1
            raise CheckFailed(f"{operation}: unexpected HTTP status {status}") from None
        return value

    def close(self):
        self.io.shutdown(wait=True, cancel_futures=True)
        for conn in self.connections:
            conn.close()


@dataclass
class Observation:
    reconnect: bool
    initial: object
    events: list = field(default_factory=list)
    reopened: dict | None = None
    terminals: int = 0
    errors: list = field(default_factory=list)


class Tracking:
    def __init__(self, http, subscribers, timeout, stop):
        self.http = http
        self.timeout = timeout
        self.stop = stop
        self.pool = ThreadPoolExecutor(max_workers=max(1, subscribers + 1), thread_name_prefix="sse")
        self.lock = Lock()
        self.active = 0
        self.peak = 0

    def watch(self, order, watching, loop):
        try:
            if watching.reconnect:
                self.read(order, watching, loop, first_only=True)
                while not self.stop.is_set() and not order.assigned.wait(.25):
                    pass
                if not self.stop.is_set():
                    self.read(order, watching, loop, reopens=True)
            else:
                self.read(order, watching, loop)
        except (OSError, ValueError, http.client.HTTPException, CheckFailed) as error:
            watching.errors.append(str(error) if isinstance(error, CheckFailed) else type(error).__name__)
        finally:
            loop.call_soon_threadsafe(watching.initial.set)

    def read(self, order, watching, loop, first_only=False, reopens=False):
        conn = self.http.connect(self.timeout)
        with self.lock:
            self.active += 1
            self.peak = max(self.peak, self.active)
        try:
            conn.request("GET", self.http.path(f"/api/orders/{order.id}/track"), headers={
                "Authorization": "Bearer " + order.customer["token"], "Accept": "text/event-stream",
            })
            response = conn.getresponse()
            if response.status != 200 or not response.getheader("Content-Type", "").startswith("text/event-stream"):
                raise CheckFailed(f"unexpected SSE response {response.status}")
            first = True
            terminal = False
            event_type = None
            data = None
            while not self.stop.is_set():
                line = response.readline(16_385)
                if not line:
                    if not terminal:
                        raise CheckFailed("SSE ended before terminal state")
                    watching.terminals += 1
                    return
                if len(line) > 16_384:
                    raise CheckFailed("SSE line exceeded 16 KiB")
                if line.startswith(b"event:"):
                    event_type = line[6:].strip()
                elif line.startswith(b"data:"):
                    data = line[5:].strip()
                elif not line.strip() and data is not None:
                    if terminal or event_type != b"tracking":
                        raise CheckFailed("unexpected SSE event")
                    event = json.loads(data)
                    if event.get("order_id") != order.id:
                        raise CheckFailed("SSE delivered an unrelated order")
                    watching.events.append((time.monotonic(), event))
                    terminal = event.get("status") in ("DELIVERED", "CANCELLED")
                    if first:
                        if reopens:
                            watching.reopened = event
                        elif event.get("status") != "PLACED" or event.get("rider_id") is not None:
                            raise CheckFailed("initial SSE snapshot was not unassigned PLACED")
                        loop.call_soon_threadsafe(watching.initial.set)
                        if first_only:
                            return
                    first = False
                    data = None
                    event_type = None
        finally:
            conn.close()
            with self.lock:
                self.active -= 1

    def close(self):
        self.pool.shutdown(wait=True, cancel_futures=True)
