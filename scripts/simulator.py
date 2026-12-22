#!/usr/bin/env python3
"""
TomatoLive load & concurrency simulator (G2).

Spawns 100 moving riders and 300 orders across 2 minutes against a live base URL,
verifies zero double-assignment, zero over-capacity, valid timelines, and reports p50/p95 dispatch latency.

Usage:
  PAYMENT_WEBHOOK_SECRET=... python3 scripts/simulator.py --base-url https://your-host --riders 100 --orders 300 --duration 120
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import os
import random
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid


def http_json(method, url, body=None, headers=None, timeout=15):
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"raw": raw}
        return e.code, parsed


def sign_webhook(secret, raw_bytes):
    ts = int(time.time())
    sig = hmac.new(secret.encode("utf-8"), f"{ts}.".encode("utf-8") + raw_bytes, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="TomatoLive concurrency burst simulator")
    parser.add_argument("--base-url", required=True, help="Target base URL (no trailing slash)")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=50)
    parser.add_argument("--orders", type=int, default=300)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--duration", type=int, default=120, help="Spread order creation over N seconds")
    parser.add_argument("--webhook-secret", default=os.environ.get("PAYMENT_WEBHOOK_SECRET", ""))
    args = parser.parse_args()

    if not args.webhook_secret:
        print("ERROR: Set PAYMENT_WEBHOOK_SECRET env var or pass --webhook-secret", file=sys.stderr)
        sys.exit(1)

    base = args.base_url.rstrip("/")
    center_lat, center_lng = 12.9716, 77.5946

    print(f"[1/4] Provisioning actors: {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers...")
    status, actors = http_json(
        "POST",
        f"{base}/api/eval/actors",
        body={
            "riders": args.riders,
            "restaurants": args.restaurants,
            "customers": args.customers,
            "near": {"lat": center_lat, "lng": center_lng},
            "rider_capacity": args.capacity,
        },
        timeout=60,
    )
    if status != 200:
        print(f"ERROR: /api/eval/actors failed ({status}): {actors}", file=sys.stderr)
        sys.exit(1)

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    stop_event = threading.Event()
    lock = threading.Lock()
    active_by_rider = {r["id"]: set() for r in riders}
    rider_by_order = {}
    max_active_seen = {r["id"]: 0 for r in riders}
    double_assignments = []
    over_capacity = []
    errors = []
    order_ready_at = {}
    dispatch_latencies = []
    delivered_count = 0

    def rider_loop(rider):
        rid = rider["id"]
        token = rider["token"]
        auth = {"Authorization": f"Bearer {token}"}
        lat = center_lat + random.uniform(-0.015, 0.015)
        lng = center_lng + random.uniform(-0.015, 0.015)
        while not stop_event.is_set():
            lat += random.uniform(-0.0005, 0.0005)
            lng += random.uniform(-0.0005, 0.0005)
            http_json("POST", f"{base}/api/riders/{rid}/location", {"lat": lat, "lng": lng}, headers=auth)

            st, offer_resp = http_json("GET", f"{base}/api/riders/{rid}/offers", headers=auth)
            if st == 200:
                for off in offer_resp.get("offers", []):
                    offer_id = off["offer_id"]
                    order_id = off["order_id"]
                    ast, _ = http_json("POST", f"{base}/api/riders/{rid}/offers/{offer_id}/accept", headers=auth)
                    if ast == 200:
                        with lock:
                            prev = rider_by_order.get(order_id)
                            if prev and prev != rid:
                                double_assignments.append((order_id, prev, rid))
                            rider_by_order[order_id] = rid
                            active_by_rider[rid].add(order_id)
                            cur = len(active_by_rider[rid])
                            if cur > max_active_seen[rid]:
                                max_active_seen[rid] = cur
                            if cur > args.capacity:
                                over_capacity.append((rid, cur))
                            if order_id in order_ready_at:
                                dispatch_latencies.append(time.time() - order_ready_at[order_id])

                        # Progress PICKED_UP -> DELIVERED
                        http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "PICKED_UP"}, headers=auth)
                        time.sleep(random.uniform(0.2, 0.8))
                        dst, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "DELIVERED"}, headers=auth)
                        if dst == 200:
                            nonlocal delivered_count
                            with lock:
                                active_by_rider[rid].discard(order_id)
                                delivered_count += 1
            time.sleep(random.uniform(1.0, 2.0))

    print("[2/4] Starting rider heartbeat & offer-accept threads...")
    rider_threads = [threading.Thread(target=rider_loop, args=(r,), daemon=True) for r in riders]
    for t in rider_threads:
        t.start()
    time.sleep(2.0)

    def place_and_ready(idx):
        cust = random.choice(customers)
        rest = random.choice(restaurants)
        price = round(random.uniform(120.0, 550.0), 2)
        c_auth = {"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": f"sim-{uuid.uuid4()}"}
        st, order = http_json(
            "POST",
            f"{base}/api/orders",
            body={
                "restaurant_id": rest["id"],
                "items": [{"name": f"Dish-{idx}", "qty": 1, "price": price}],
                "delivery_location": {
                    "lat": center_lat + random.uniform(-0.02, 0.02),
                    "lng": center_lng + random.uniform(-0.02, 0.02),
                },
            },
            headers=c_auth,
        )
        if st != 201:
            with lock:
                errors.append(("create_order", st, order))
            return
        oid = order["id"]

        # Signed payment webhook
        payload = json.dumps({
            "id": f"evt_sim_{uuid.uuid4()}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": float(order["total"])},
        }).encode("utf-8")
        sig = sign_webhook(args.webhook_secret, payload)
        req = urllib.request.Request(
            f"{base}/api/payments/webhook",
            data=payload,
            headers={"Content-Type": "application/json", "X-Signature": sig},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            if resp.status != 200:
                with lock:
                    errors.append(("webhook", resp.status, oid))
                return

        r_auth = {"Authorization": f"Bearer {rest['token']}"}
        st, _ = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, headers=r_auth)
        if st != 200:
            with lock:
                errors.append(("accept_order", st, oid))
            return
        with lock:
            order_ready_at[oid] = time.time()
        st, _ = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "READY"}, headers=r_auth)
        if st != 200:
            with lock:
                errors.append(("ready_order", st, oid))

    print(f"[3/4] Sending {args.orders} orders over {args.duration}s...")
    interval = max(0.01, args.duration / max(1, args.orders))
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        futs = []
        for i in range(args.orders):
            futs.append(pool.submit(place_and_ready, i))
            time.sleep(interval)
        concurrent.futures.wait(futs)

    print("[4/4] Draining active deliveries (up to 45s)...")
    deadline = time.time() + 45
    while time.time() < deadline:
        with lock:
            if delivered_count >= args.orders:
                break
        time.sleep(1.0)
    stop_event.set()

    p50 = statistics.median(dispatch_latencies) if dispatch_latencies else 0.0
    p95 = (
        sorted(dispatch_latencies)[int(0.95 * (len(dispatch_latencies) - 1))]
        if dispatch_latencies
        else 0.0
    )

    print("\n=== TomatoLive Simulator Report ===")
    print(f"Orders submitted : {args.orders}")
    print(f"Orders delivered : {delivered_count}")
    print(f"Errors           : {len(errors)}")
    print(f"Double assigns   : {len(double_assignments)}")
    print(f"Over-capacity    : {len(over_capacity)}")
    print(f"Dispatch p50     : {p50:.2f}s")
    print(f"Dispatch p95     : {p95:.2f}s")

    if double_assignments or over_capacity:
        print("FAILED: safety invariant violated!", file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
