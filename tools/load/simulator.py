"""Tomato Live HTTP load simulator. Python 3.11+, standard library only."""

import argparse
import asyncio
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import datetime
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import platform
import random
import subprocess
import sys
from threading import Event
import time
from urllib.parse import urlsplit
from uuid import uuid4

from audit import Audit
from observations import CheckFailed, Http, Observation, Tracking, distribution, utc_now


PROFILES = {
    "smoke": (6, 2, 4, 8, 4, 4, 2),
    "g2": (100, 20, 40, 200, 60, 18, 6),
    "evaluation": (100, 20, 50, 300, 120, 24, 8),
}
METERS = ("tomato.dispatch.retries", "tomato.dispatch.offers.expired", "tomato.dispatch.offers.accepted")
TERMINAL = ("DELIVERED", "CANCELLED")


def require(condition, label):
    if not condition:
        raise CheckFailed(label)


def offset(origin, north_m, east_m):
    lat, lng = origin
    return round(lat + north_m / 111_195, 8), round(lng + east_m / (111_195 * math.cos(math.radians(lat))), 8)


def distance(a, b):
    # Equirectangular approximation over the small synthetic city region.
    north = b[0] - a[0]
    east = (b[1] - a[1]) * math.cos(math.radians((a[0] + b[0]) / 2))
    return 111_195 * math.hypot(north, east)


def scattered(randomizer, origin, radius):
    heading = randomizer.uniform(0, 2 * math.pi)
    meters = radius * math.sqrt(randomizer.random())
    return offset(origin, meters * math.cos(heading), meters * math.sin(heading))


def spread(total, count):
    return {index * total // count for index in range(count)}


def instant(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


@dataclass
class Order:
    number: int
    customer: dict = field(repr=False)
    restaurant: dict = field(repr=False)
    pickup: tuple
    delivery: tuple
    prep: float
    id: str | None = None
    placed: float = 0
    ready_started: float = 0
    ready_server: str | None = None
    rider: str | None = None
    offer: str | None = None
    accepted_at: float = 0
    delivered_at: float = 0
    assigned: Event = field(default_factory=Event)
    watchers: list = field(default_factory=list)
    support: dict | None = None

    @property
    def path(self):
        return f"/api/orders/{self.id}"


@dataclass
class Rider:
    actor: dict = field(repr=False)
    home: tuple
    anchor: tuple
    pace: float
    queue: asyncio.Queue = field(default_factory=asyncio.Queue)
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    motion: tuple | None = None
    pings: list = field(default_factory=list)

    def position(self, now):
        if self.motion is None:
            return self.anchor
        origin, target, started, duration = self.motion
        fraction = min(1.0, (now - started) / duration)
        return tuple(round(a + (b - a) * fraction, 8) for a, b in zip(origin, target))


def parameters():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", choices=PROFILES)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--compose-project", help="Dedicated tomato-phase9-* project for read-only evidence")
    parser.add_argument("--docker-context", default="desktop-linux")
    parser.add_argument("--revision", default="unspecified")
    parser.add_argument("--report", type=Path, default=Path("target/phase9/run"))
    for name in ("riders", "restaurants", "customers", "orders", "subscribers", "support-samples"):
        parser.add_argument("--" + name, type=int)
    parser.add_argument("--submission-seconds", type=float)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--lat", type=float, default=28.4744)
    parser.add_argument("--lng", type=float, default=77.504)
    parser.add_argument("--rider-radius-m", type=float, default=120)
    parser.add_argument("--delivery-radius-m", type=float, default=160)
    parser.add_argument("--speed-kmh", type=float, default=20)
    parser.add_argument("--ping-seconds", type=float, default=5)
    parser.add_argument("--offer-poll-seconds", type=float, default=1.5)
    parser.add_argument("--prep-min", type=float, default=2)
    parser.add_argument("--prep-max", type=float, default=6)
    parser.add_argument("--pickup-min", type=float, default=3)
    parser.add_argument("--delivery-min", type=float, default=5)
    parser.add_argument("--handoff-seconds", type=float, default=1)
    parser.add_argument("--workers", type=int, default=24)
    parser.add_argument("--http-timeout", type=float, default=10)
    parser.add_argument("--timeout", type=float, default=360)
    parser.add_argument("--seed", type=int, default=910)
    a = parser.parse_args()
    keys = ("riders", "restaurants", "customers", "orders", "submission_seconds", "subscribers", "support_samples")
    for key, default in zip(keys, PROFILES[a.profile]):
        if getattr(a, key) is None:
            setattr(a, key, default)
    if not (2 <= a.riders <= 1000 and 2 <= a.customers <= 1000 and 1 <= a.restaurants <= 1000
            and 2 <= a.orders <= 1000 and 1 <= a.workers <= 128 and 1 <= a.capacity <= 10
            and 0 <= a.subscribers <= min(a.orders, 100) and 0 <= a.support_samples <= a.orders):
        parser.error("Invalid actor, order, worker, capacity or observer count.")
    finite = (a.lat, a.lng, a.submission_seconds, a.rider_radius_m, a.delivery_radius_m, a.speed_kmh, a.ping_seconds,
              a.offer_poll_seconds, a.prep_min, a.prep_max, a.pickup_min, a.delivery_min,
              a.handoff_seconds, a.http_timeout, a.timeout)
    if not (all(math.isfinite(v) for v in finite) and abs(a.lat) < 84 and abs(a.lng) < 179
            and 0 < a.submission_seconds < a.timeout <= 1800 and 0 < a.speed_kmh <= 100
            and 0 < a.rider_radius_m <= 3000 and 0 < a.delivery_radius_m <= 3000
            and 0 < a.ping_seconds < 60 and a.offer_poll_seconds > 0 and a.http_timeout > 0
            and 0 <= a.prep_min <= a.prep_max and a.pickup_min > 0 and a.delivery_min > 0 and a.handoff_seconds >= 0):
        parser.error("Invalid timing or geographic configuration.")
    if a.support_samples and not a.compose_project:
        parser.error("Support sampling requires a dedicated Compose project with AI disabled. Use --support-samples 0 otherwise.")
    addr = urlsplit(a.base_url)
    if (addr.scheme not in ("https", "http") or not addr.hostname or addr.username or addr.password
            or addr.query or addr.fragment):
        parser.error("Provide a base URL without credentials, query, or fragment.")
    return a, addr


class Simulation:
    def __init__(self, args, address, secret):
        self.a = args
        self.secret = secret
        self.http = Http(address, args.workers, args.http_timeout)
        self.audit = Audit(args.compose_project, args.docker_context, args.base_url) if args.compose_project else None
        self.stop = Event()
        self.tracker = Tracking(self.http, args.subscribers, max(15, args.ping_seconds * 3), self.stop)
        self.random = random.Random(args.seed)
        self.run_id = uuid4().hex
        self.center = (args.lat, args.lng)
        self.orders = []
        self.by_id = {}
        self.riders = []
        self.customers = []
        self.counters = Counter()
        self.times = defaultdict(list)
        self.failures = Counter()
        self.samples = []
        self.resources = {}
        self.submit_starts = []
        self.creation_acks = []
        self.watch_tasks = []
        self.background = []
        self.work = []
        self.start = 0
        self.evidence = {}
        self.metrics_before = {}
        self.metrics_after = {}
        self.watch_indices = spread(args.orders, args.subscribers)
        self.support_indices = spread(args.orders, args.support_samples)

    async def post(self, op, path, actor, body=None, expected=(200,), headers=None):
        return await self.http.request(op, "POST", path, actor["token"] if actor else None, body, expected, headers)

    async def status(self, order, actor, status, op=None, expected=(200,)):
        return await self.post(op or status.lower(), order.path + "/status", actor, {"status": status}, expected)

    async def provision(self):
        actors = await self.post("provision", "/api/eval/actors", None, {
            "riders": self.a.riders, "restaurants": self.a.restaurants, "customers": self.a.customers,
            "near": dict(zip(("lat", "lng"), self.center)), "rider_capacity": self.a.capacity,
        })
        self.customers = actors["customers"]
        restaurants = actors["restaurants"]
        require(len(actors["riders"]) == self.a.riders and len(self.customers) == self.a.customers
                and len(restaurants) == self.a.restaurants, "actor count mismatch")
        pickups = await asyncio.to_thread(self.audit.pickups, [item["id"] for item in restaurants]) if self.audit else {}
        for actor in actors["riders"]:
            position = scattered(self.random, self.center, self.a.rider_radius_m)
            self.riders.append(Rider(actor, position, position, self.a.speed_kmh / 3.6))
        for number in range(self.a.orders):
            restaurant = restaurants[number % len(restaurants)]
            pickup = tuple(pickups.get(restaurant["id"], self.center))
            self.orders.append(Order(number, self.customers[number % len(self.customers)], restaurant, pickup,
                                     scattered(self.random, self.center, self.a.delivery_radius_m),
                                     self.random.uniform(self.a.prep_min, self.a.prep_max)))

    async def metrics(self):
        values = {}
        if self.audit is None:
            return values
        for meter in METERS:
            result = await self.http.request("metrics", "GET", "/actuator/metrics/" + meter,
                                             self.customers[0]["token"], expected=(200, 404))
            values[meter] = next((measurement["value"] for measurement in (result or {}).get("measurements", [])
                                  if measurement["statistic"] == "COUNT"), 0)
        return values

    async def ping(self, rider, op="location"):
        async with rider.lock:
            started = time.monotonic()
            point = rider.position(started)
            await self.post(op, f"/api/riders/{rider.actor['id']}/location", rider.actor,
                            dict(zip(("lat", "lng"), point)), (204,))
            rider.pings.append((started, point, op))
            self.counters[op] += 1

    async def routine_pings(self, rider, slot):
        await asyncio.sleep(self.a.ping_seconds * (slot + 1) / len(self.riders))
        while True:
            started = time.monotonic()
            await self.ping(rider)
            await asyncio.sleep(max(0, self.a.ping_seconds - (time.monotonic() - started)))

    async def travel(self, rider, target, minimum):
        now = time.monotonic()
        current = rider.position(now)
        duration = max(minimum, distance(current, target) / rider.pace)
        rider.motion = (current, target, now, duration)
        await asyncio.sleep(duration)
        rider.anchor, rider.motion = target, None

    async def idle(self, rider):
        # Move toward small alternating targets around this rider's starting point.
        north = -12 if rider.anchor[0] > rider.home[0] else 12
        await self.travel(rider, offset(rider.home, north, 0), self.a.ping_seconds * 2)

    async def fulfil(self, rider):
        while True:
            if rider.queue.empty():
                order = await self.next_assignment(rider)
            else:
                order = rider.queue.get_nowait()
            await self.travel(rider, order.pickup, self.a.pickup_min)
            await asyncio.sleep(self.a.handoff_seconds)
            await self.ping(rider, "pickup_ping")
            if order.number == 0:
                other = next(item.actor for item in self.riders if item.actor["id"] != rider.actor["id"])
                reply = await self.status(order, other, "PICKED_UP", "wrong_pickup", (403,))
                require(reply.get("code") == "FORBIDDEN", "unassigned pickup did not return FORBIDDEN")
                self.counters["unassigned_pickup_rejected"] += 1
            await self.status(order, rider.actor, "PICKED_UP")
            self.counters["picked_up"] += 1
            if order.number in self.support_indices:
                await self.ask(order, "PICKED_UP", "IN_TRANSIT")
            await self.travel(rider, order.delivery, self.a.delivery_min)
            await self.ping(rider, "delivery_ping")
            if order.number == 0:
                reply = await self.status(order, other, "DELIVERED", "wrong_delivery", (403,))
                require(reply.get("code") == "FORBIDDEN", "unassigned delivery did not return FORBIDDEN")
                self.counters["unassigned_delivery_rejected"] += 1
            await self.status(order, rider.actor, "DELIVERED")
            order.delivered_at = time.monotonic()
            self.times["created_to_delivery"].append(order.delivered_at - order.placed)
            self.times["assigned_to_delivery"].append(order.delivered_at - order.accepted_at)
            if order.number == 0:
                reply = await self.status(order, rider.actor, "PICKED_UP", "terminal_reversal", (409,))
                require(reply.get("code") == "INVALID_ORDER_TRANSITION", "terminal state accepted an illegal transition")
                self.counters["terminal_reversal_rejected"] += 1
            self.counters["delivered"] += 1
            if self.counters["delivered"] == self.a.orders:
                self.done.set()

    async def next_assignment(self, rider):
        pending = asyncio.create_task(rider.queue.get())
        try:
            while not pending.done():
                motion = asyncio.create_task(self.idle(rider))
                try:
                    await asyncio.wait((pending, motion), return_when=asyncio.FIRST_COMPLETED)
                finally:
                    if not motion.done():
                        now = time.monotonic()
                        rider.anchor, rider.motion = rider.position(now), None
                        motion.cancel()
                        await asyncio.gather(motion, return_exceptions=True)
                if motion.done() and not motion.cancelled():
                    motion.result()
            return pending.result()
        finally:
            if not pending.done():
                pending.cancel()
                await asyncio.gather(pending, return_exceptions=True)

    async def discover(self, rider, slot):
        actor = rider.actor
        path = f"/api/riders/{actor['id']}/offers"
        await asyncio.sleep(self.a.offer_poll_seconds * slot / len(self.riders))
        while True:
            polled = time.monotonic()
            result = await self.http.request("offer_poll", "GET", path, actor["token"])
            for offer in result["offers"]:
                order = self.by_id.get(offer["order_id"])
                require(order is not None, "offer for an unrelated order on a simulator rider")
                await self.take_offer(order, rider, path + "/" + offer["offer_id"] + "/accept", offer["offer_id"])
            await asyncio.sleep(max(0, self.a.offer_poll_seconds - (time.monotonic() - polled)))

    async def take_offer(self, order, rider, path, offer_id):
        found = time.monotonic()
        rider_id = rider.actor["id"]
        if order.rider == rider_id and order.offer == offer_id:
            return
        request = self.post("offer_accept", path, rider.actor, expected=(200, 409))
        if order.number == 0 and order.rider is None:
            primary, duplicate = await asyncio.gather(
                request, self.post("duplicate_accept", path, rider.actor, expected=(200, 409)),
            )
            if not primary.get("code"):
                require(primary == duplicate, "duplicate accept returned a different assignment")
                self.counters["duplicate_accept_identical"] += 1
        else:
            primary = await request
        if primary.get("code") == "OFFER_EXPIRED":
            self.counters["expired_accept_rejected"] += 1
            return
        require(primary == {"order_id": order.id, "rider_id": rider_id, "offer_id": offer_id}, "unexpected assignment identity")
        require(order.rider is None, "order had multiple successful assignments")
        order.rider, order.offer, order.accepted_at = rider_id, offer_id, time.monotonic()
        self.times["ready_request_to_offer_discovery"].append(found - order.ready_started)
        self.times["offer_discovery_to_accept"].append(order.accepted_at - found)
        self.counters["assigned"] += 1
        order.assigned.set()
        rider.queue.put_nowait(order)

    async def ask(self, order, status, stage):
        response = await self.post("support", "/api/support/ask", order.customer,
                                   {"order_id": order.id, "question": "Where is my order and why is it late?"})
        require(response["response_mode"] == "FALLBACK" and response["order_id"] == order.id
                and response["order_status"] == status and response["fulfilment_stage"] == stage
                and response["lateness"] == "NO_PROMISED_DEADLINE", "support returned inconsistent order facts")
        if status == "PICKED_UP":
            evidence = response["evidence"]
            require(response["dispatch_state"] == "ASSIGNED" and evidence["rider_assigned"]
                    and evidence["rider_online"] is True and type(evidence["eta_seconds"]) is int,
                    "support returned inconsistent live facts")
            order.support = evidence
        self.counters["support_consistent"] += 1

    async def order(self, order):
        due = self.start + self.a.submission_seconds * order.number / (self.a.orders - 1)
        await asyncio.sleep(max(0, due - time.monotonic()))
        self.submit_starts.append(time.monotonic())
        key = {"Idempotency-Key": f"phase9-{self.run_id}-{order.number}"}
        body = {"restaurant_id": order.restaurant["id"], "total": 249.50,
                "delivery_lat": order.delivery[0], "delivery_lng": order.delivery[1]}
        primary = self.post("create", "/api/orders", order.customer, body, (200, 201), key)
        if order.number == 0:
            created, duplicate = await asyncio.gather(
                primary, self.post("duplicate_create", "/api/orders", order.customer, body, (200, 201), key),
            )
            require(created["id"] == duplicate["id"], "duplicate create returned a different order")
            self.counters["duplicate_create_identical"] += 1
        else:
            created = await primary
        order.id, order.placed = created["id"], time.monotonic()
        self.creation_acks.append(order.placed)
        require(order.id not in self.by_id, "distinct idempotency keys returned the same order")
        self.by_id[order.id] = order
        self.counters["created"] += 1
        await self.open_tracking(order)
        if order.number == 0:
            rejected = await self.status(order, order.restaurant, "ACCEPTED", "unpaid_accept", (409,))
            require(rejected.get("code") == "ORDER_PAYMENT_REQUIRED", "unpaid order was not rejected")
            self.counters["unpaid_accept_rejected"] += 1
        await self.payment(order)
        await self.status(order, order.restaurant, "ACCEPTED")
        await asyncio.sleep(order.prep)
        order.ready_started = time.monotonic()
        ready = await self.status(order, order.restaurant, "READY")
        order.ready_server = ready["updated_at"]
        self.counters["ready"] += 1

    async def open_tracking(self, order):
        if order.number not in self.watch_indices:
            return
        loop = asyncio.get_running_loop()
        for reconnect in ([False, True] if order.number == 0 else [False]):
            observer = Observation(reconnect, asyncio.Event())
            order.watchers.append(observer)
            self.watch_tasks.append(loop.run_in_executor(self.tracker.pool, self.tracker.watch, order, observer, loop))
        await asyncio.wait_for(asyncio.gather(*(observer.initial.wait() for observer in order.watchers)),
                               timeout=self.a.http_timeout)
        require(not any(observer.errors for observer in order.watchers), "failed to receive an initial SSE snapshot")
        if order.number == 0:
            other = next(customer for customer in self.customers if customer["id"] != order.customer["id"])
            reply = await self.http.request("foreign_track", "GET", order.path + "/track", other["token"], expected=(403,))
            require(reply.get("code") == "FORBIDDEN", "cross-customer SSE did not return FORBIDDEN")
            self.counters["foreign_track_rejected"] += 1

    async def payment(self, order):
        body = json.dumps({"id": f"phase9_{self.run_id}_{order.number}", "type": "payment.succeeded",
                           "data": {"order_id": order.id, "amount": 249.50}}, separators=(",", ":")).encode()
        epoch = str(int(time.time()))
        digest = hmac.new(self.secret, epoch.encode() + b"." + body, hashlib.sha256).hexdigest()
        signed = {"X-Signature": f"t={epoch},v1={digest}"}
        primary = self.post("payment", "/api/payments/webhook", None, body, (200,), signed)
        if order.number == 0:
            verified, duplicate = await asyncio.gather(
                primary, self.post("duplicate_payment", "/api/payments/webhook", None, body, (200,), signed),
            )
            require(verified == duplicate == {"status": "verified"}, "duplicate payment did not replay verification")
            self.counters["duplicate_payment_identical"] += 1
        else:
            require((await primary) == {"status": "verified"}, "payment response did not confirm verification")
        self.counters["paid"] += 1

    async def monitor(self):
        riders = [rider.actor["id"] for rider in self.riders]
        next_progress = 0
        while True:
            started = time.monotonic()
            elapsed = started - self.start
            if self.audit:
                sample = await asyncio.to_thread(self.audit.sample, riders)
                self.samples.append(sample)
            if elapsed >= next_progress:
                print(f"[{self.a.profile} {elapsed:5.1f}s] created={self.counters['created']}/{self.a.orders} "
                      f"ready={self.counters['ready']} assigned={self.counters['assigned']} "
                      f"delivered={self.counters['delivered']} sse={self.tracker.active}", flush=True)
                next_progress = elapsed + 10
            await asyncio.sleep(max(0, (2 if self.audit else 5) - (time.monotonic() - started)))

    async def sample_resources(self):
        if not self.audit:
            return
        await asyncio.sleep(max(2, self.a.submission_seconds / 2))
        try:
            self.resources["mid_submission"] = await asyncio.to_thread(self.audit.resources)
        except (RuntimeError, OSError, subprocess.TimeoutExpired):
            self.resources["mid_submission"] = "unavailable"

    async def run_work(self):
        await asyncio.gather(*(self.ping(rider, "initial_ping") for rider in self.riders))
        self.metrics_before = await self.metrics()
        self.start = time.monotonic()
        self.started_utc = utc_now()
        self.done = asyncio.Event()
        for slot, rider in enumerate(self.riders):
            self.background.extend(asyncio.create_task(task) for task in (
                self.routine_pings(rider, slot), self.discover(rider, slot), self.fulfil(rider),
            ))
        self.background.append(asyncio.create_task(self.monitor()))
        self.resource_task = asyncio.create_task(self.sample_resources())
        self.work = [asyncio.create_task(self.order(order)) for order in self.orders]
        drained = asyncio.create_task(self.done.wait())
        while not drained.done():
            watched = set(self.background + [job for job in self.work if not job.done()] + [drained])
            await asyncio.wait(watched, return_when=asyncio.FIRST_COMPLETED)
            for task in self.background + self.work:
                if task.done():
                    task.result()
        await asyncio.gather(*self.work)
        await asyncio.wait_for(asyncio.gather(*self.watch_tasks), timeout=self.a.http_timeout)

    async def run(self):
        self.started_utc = utc_now()
        try:
            await self.provision()
            await asyncio.wait_for(self.run_work(), timeout=self.a.timeout)
        except CheckFailed as error:
            self.failures[str(error)] += 1
        except Exception as error:
            self.failures["workload " + type(error).__name__] += 1
        finally:
            self.stop.set()
            for task in self.background + self.work:
                task.cancel()
            await asyncio.gather(*self.background, *self.work, return_exceptions=True)
            if hasattr(self, "resource_task"):
                if not self.resource_task.done():
                    self.resource_task.cancel()
                await asyncio.gather(self.resource_task, return_exceptions=True)
        if self.audit and self.customers and self.riders:
            try:
                self.metrics_after = await self.metrics()
                self.evidence = await asyncio.to_thread(self.audit.final,
                    [customer["id"] for customer in self.customers], [rider.actor["id"] for rider in self.riders])
            except Exception as error:
                self.failures["final audit " + type(error).__name__] += 1
        return self.report()

    def report(self):
        self.tracker.close()
        self.http.close()
        timeline = self.evidence.pop("timeline", {})
        for order in self.orders:
            if order.ready_server and order.id in timeline:
                ready = instant(order.ready_server)
                offered, assigned, _ = timeline[order.id]
                if offered:
                    self.times["server_ready_to_first_offer"].append((instant(offered) - ready).total_seconds())
                if assigned:
                    self.times["server_ready_to_assignment"].append((instant(assigned) - ready).total_seconds())
        sse = self.track_results()
        for rider in self.riders:
            periodic = [started for started, _, operation in rider.pings if operation == "location"]
            self.times["periodic_ping_interval"].extend(end - start for start, end in zip(periodic, periodic[1:]))
        self.check_results(sse)
        elapsed = max(self.creation_acks, default=self.start) - self.start if self.start else 0
        submission = max(self.submit_starts, default=self.start) - self.start if self.start else 0
        complete = max((order.delivered_at for order in self.orders), default=0)
        ready_first = self.times.get("server_ready_to_first_offer", [])
        if ready_first and min(ready_first) < 0:
            self.failures["negative server offer latency"] += 1
        requests = sum(self.http.results.values())
        expected_rejections = sum(count for key, count in self.http.results.items()
                                  if key.rsplit(":", 1)[-1] not in ("200", "201", "204"))
        return {
            "passed": not self.failures and not self.http.failures,
            "config": {key: str(value) if isinstance(value, Path) else value for key, value in vars(self.a).items()},
            "environment": {"python": platform.python_version(), "platform": platform.platform(),
                            "postgres_pickup_coordinates": self.audit is not None, "resources": self.resources},
            "started_at": self.started_utc, "finished_at": utc_now(),
            "timings": {"submission_start_window_s": round(submission, 3), "last_create_ack_s": round(elapsed, 3),
                        "drain_after_last_create_ack_s": round(max(0, complete - self.start - elapsed), 3),
                        "final_delivery_s": round(complete - self.start, 3) if complete else None,
                        "completed_by_120s": sum(0 < order.delivered_at <= self.start + 120 for order in self.orders)},
            "counts": dict(self.counters), "http": {"responses": requests,
                "successful": requests - expected_rejections, "non_2xx": expected_rejections,
                "status_by_operation": dict(self.http.results), "unexpected": dict(self.http.failures),
                "durations": {name: distribution(values) for name, values in self.http.times.items()}},
            "latencies": {name: distribution(values) for name, values in self.times.items()},
            "dispatch_counter_deltas": {name: self.metrics_after[name] - self.metrics_before.get(name, 0)
                                        for name in self.metrics_after},
            "audit": self.evidence, "active_samples": {
                "count": len(self.samples), "observed_peak": max((x["max_occupied"] for x in self.samples), default=None),
                "violations": sum(x["violations"] for x in self.samples),
            },
            "sse": sse, "failed_checks": dict(self.failures),
        }

    def track_results(self):
        counts = Counter()
        errors = Counter()
        delays = []
        rider_map = {rider.actor["id"]: rider for rider in self.riders}
        for order in self.orders:
            for watcher in order.watchers:
                counts["subscriptions"] += 1
                counts["stream_errors"] += len(watcher.errors)
                errors.update(watcher.errors)
                counts["terminal_eof"] += watcher.terminals
                events = watcher.events
                if not events:
                    continue
                counts["initial_snapshots"] += 1
                if watcher.reopened and watcher.reopened["rider_id"] == order.rider:
                    counts["reconnects_with_current_assignment"] += 1
                if not watcher.reconnect:
                    counts["pickup_seen"] += int(any(event["status"] == "PICKED_UP" for _, event in events))
                matched = set()
                candidate = set()
                last_eta = None
                last_position = None
                online_count = 0
                rider = rider_map.get(order.rider)
                for received, event in events:
                    identifier = event["rider_id"]
                    point = event["rider_location"]
                    eta = event["eta_seconds"]
                    online = event["rider_online"]
                    terminal = event["status"] in TERMINAL
                    if identifier is not None and identifier != order.rider:
                        counts["assignment_mismatches"] += 1
                    if ((identifier is None or terminal) and (point is not None or online is not None)
                            or online is not True and eta is not None and not terminal
                            or terminal and event["rider_location_updated_at"] is not None
                            or event["status"] == "DELIVERED" and (identifier != order.rider or eta != 0)):
                        counts["invalid_tracking_states"] += 1
                    if order.support and event["status"] == "PICKED_UP" and online is True and (
                            order.support["rider_location_updated_at"] == event["rider_location_updated_at"]):
                        counts["support_eta_comparisons"] += 1
                        counts["support_eta_mismatches"] += int(order.support["eta_seconds"] != eta)
                    if not rider or online is not True or not point:
                        continue
                    online_count += 1
                    latlng = (point["lat"], point["lng"])
                    if last_eta is not None and eta != last_eta:
                        counts["eta_changes"] += 1
                    last_eta = eta
                    if latlng != last_position:
                        if last_position is not None:
                            counts["location_changes"] += 1
                        last_position = latlng
                        for timestamp, position, _ in reversed(rider.pings):
                            if received >= timestamp >= order.accepted_at - .25 and distance(position, latlng) < .7:
                                matched.add(timestamp)
                                delays.append(received - timestamp)
                                break
                if online_count:
                    counts["assigned_location_seen"] += 1
                if rider and len(events) > 1:
                    previous = None
                    for timestamp, position, _ in rider.pings:
                        if (max(events[0][0], order.accepted_at) <= timestamp < order.delivered_at - 1
                                and (previous is None or distance(position, previous) >= .7)):
                            candidate.add(timestamp)
                            previous = position
                    counts["eligible_position_pings"] += len(candidate)
                    counts["unmatched_position_pings"] += len(candidate - matched)
        return {**counts, "client_peak": self.tracker.peak, "client_remaining": self.tracker.active,
                "matched_location_propagation": distribution(delays), "errors": dict(errors)}

    def check_results(self, sse):
        for name in ("created", "paid", "ready", "assigned", "picked_up", "delivered"):
            if self.counters[name] != self.a.orders:
                self.failures[f"incomplete {name} count"] += 1
        for name in ("duplicate_create_identical", "duplicate_payment_identical", "duplicate_accept_identical",
                     "unpaid_accept_rejected", "unassigned_pickup_rejected", "unassigned_delivery_rejected",
                     "terminal_reversal_rejected"):
            if self.counters[name] != 1:
                self.failures[f"missing check {name}"] += 1
        if self.audit:
            for name in ("orders", "verified_payments", "completed_assignments"):
                if self.evidence.get(name) != self.a.orders:
                    self.failures[f"unexpected database {name}"] += 1
            for name in ("duplicate_order_keys", "duplicate_payments", "duplicate_assignments",
                         "historical_capacity_violations", "open_offers", "outstanding_jobs", "occupancy"):
                if self.evidence.get(name) != 0:
                    self.failures[f"unexpected database {name}"] += 1
            if not self.samples or any(sample["violations"] for sample in self.samples):
                self.failures["missing or violating live capacity samples"] += 1
        if self.a.support_samples and self.counters["support_consistent"] != self.a.support_samples:
            self.failures["missing or inconsistent support evidence"] += 1
        if self.a.subscribers:
            count = self.a.subscribers + 1
            for key in ("subscriptions", "initial_snapshots", "terminal_eof", "assigned_location_seen"):
                if sse.get(key) != count:
                    self.failures[f"incomplete SSE {key}"] += 1
            for key in ("stream_errors", "assignment_mismatches", "invalid_tracking_states",
                        "support_eta_mismatches", "client_remaining"):
                if sse.get(key, 0):
                    self.failures[f"unexpected SSE {key}"] += 1
            if (sse.get("reconnects_with_current_assignment") != 1 or self.counters["foreign_track_rejected"] != 1
                    or sse.get("pickup_seen", 0) == 0 or sse.get("location_changes", 0) == 0
                    or sse.get("eta_changes", 0) == 0):
                self.failures["missing SSE isolation, reconnect, status, movement or ETA evidence"] += 1


def save(report):
    path = Path(report["config"]["report"])
    path.parent.mkdir(parents=True, exist_ok=True)
    path.with_suffix(".json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    counts = report["counts"]
    settings = report["config"]
    http = report["http"]
    text = [
        f"# Phase 9 {report['config']['profile']} workload",
        "", f"Result **{'PASS' if report['passed'] else 'FAIL'}**",
        "", f"Revision {settings['revision']}, seed {settings['seed']}, {settings['riders']} riders, "
        f"{settings['orders']} planned orders, {settings['submission_seconds']} s planned submission.",
        f"Start {report['started_at']}, finish {report['finished_at']}.",
        "", f"Created {counts.get('created', 0)}, assigned {counts.get('assigned', 0)}, "
        f"delivered {counts.get('delivered', 0)}, outstanding "
        f"{counts.get('created', 0) - counts.get('delivered', 0)}.",
        f"HTTP {http['responses']} responses, {http['successful']} successful, "
        f"{http['non_2xx']} non-2xx, {sum(http['unexpected'].values())} unexpected outcomes.",
        "", "## Timing", "", "| Metric | Observed |", "| --- | --- |",
    ]
    text += [f"| {key} | {value} |" for key, value in report["timings"].items()]
    text += ["", "## Latencies in milliseconds", "",
             "| Metric | Samples | Median | p95 | p99 | Max |", "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for label, stats in {**report["http"]["durations"], **report["latencies"],
                         "matched SSE location": report["sse"]["matched_location_propagation"]}.items():
        numbers = (stats.get(key, "-") for key in ("count", "p50_ms", "p95_ms", "p99_ms", "max_ms"))
        text.append(f"| {label} | " + " | ".join(map(str, numbers)) + " |")
    for title, key in (("Environment", "environment"), ("Database audit", "audit"), ("Live occupancy", "active_samples"), ("SSE", "sse"),
                       ("Dispatch counters", "dispatch_counter_deltas"), ("Failed checks", "failed_checks")):
        text.extend(["", f"## {title}", "", "~~~json", json.dumps(report[key], indent=2), "~~~"])
    text.extend(["", f"See {path.with_suffix('.json').name} for configuration and HTTP outcomes.", ""])
    path.with_suffix(".md").write_text("\n".join(text), encoding="utf-8")
    print(f"[{report['config']['profile']}] {'PASS' if report['passed'] else 'FAIL'} reports={path}", flush=True)


def main():
    args, address = parameters()
    secret = os.environ.get("PHASE9_WEBHOOK_SECRET")
    if not secret:
        sys.exit("Set PHASE9_WEBHOOK_SECRET to the disposable project's webhook secret.")
    try:
        simulation = Simulation(args, address, secret.encode())
        report = asyncio.run(simulation.run())
    except (ValueError, RuntimeError, OSError) as error:
        sys.exit(f"Could not run the workload ({type(error).__name__}). Check the profile and disposable project.")
    save(report)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
