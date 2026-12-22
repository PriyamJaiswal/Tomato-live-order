# TomatoLive

Real-time food order dispatch, tracking, signed payment webhooks, and grounded AI support backend built with **Java 21 + Spring Boot 4.1.4 + PostgreSQL 16 + Redis 7**.

- **Architecture:** [`ARCHITECTURE.md`](ARCHITECTURE.md)
- **API & Realtime Spec:** [`docs/API_SPEC.md`](docs/API_SPEC.md)
- **Schema:** [`src/main/resources/db/migration/V1__init.sql`](src/main/resources/db/migration/V1__init.sql)
- **Swagger UI:** `/docs` (`GET /` redirects `302` to `/docs`)

---

## Feature Status

| Module | Status | Notes |
| :--- | :--- | :--- |
| **M1** Auth, RBAC & Uniform Errors | Implemented | Nimbus HS256 JWT, `/api/auth/register` (blocks `ADMIN`), `/api/auth/login`, flag-gated `/api/eval/actors` |
| **M2** Orders, Idempotency & State Machine | Implemented | Insert-first SHA-256 `Idempotency-Key` (`422` on hash mismatch), `403`-before-`409`, `PAID` before `ACCEPTED`, safe `READY` cancel |
| **M3** Rider Locations & Offline Sweep | Implemented | Pipelined Redis `GEOADD` + `ZADD riders:last_seen`, 25s Postgres throttle (`DEL` on failure), atomic Lua 60s offline sweep, startup `ZADD GT` warm-up |
| **M4** Async Dispatch Worker | Implemented | Postgres `SKIP LOCKED` queue + `dispatch:nudge` Pub/Sub wakeup, global lock order `orders -> dispatch_offers -> riders` (`FOR NO KEY UPDATE`), `3->7->15 km` GEO rings w/ Haversine fallback, 60s cooldown, 30s `clock_timestamp()` timeout sweeper |
| **M5** SSE Live Tracking & ETA | Implemented | `GET /api/orders/:id/track`, subscribe-first Redis Pub/Sub snapshot-then-stream buffer, `EmitterHandle` w/ `ReentrantLock` + latest-pending location slot, 15s `: keep-alive`, Haversine ETA (`25 km/h`) |
| **M6** Payment Webhooks | Implemented | Raw-body HMAC-SHA256 `X-Signature` (`|now - t| <= 300s`, constant-time compare over all `v1=` values), duplicate `event_id` returns **`200 OK` (`already_processed`)**, `400 AMOUNT_MISMATCH` keeps `PENDING`, `PAYMENT_AFTER_CANCEL` audit event |
| **M7** AI Support & Delay Classifier | Implemented | `POST /api/support/ask` + admin `GET /api/ops/delays`, exact 4 read-only tools, optional OpenAI-compatible HTTP client (5s timeout, no `@Transactional`), grounding check + deterministic fallback |
| **Bonus #1** Rate Limiting | Flag-gated | `RATE_LIMIT_ENABLED=false` (4 sliding-window tiers: `AUTH` 20/min IP, `SUPPORT` 20/min Actor, `LOCATION` 120/min Actor, `DEFAULT` 120/min Actor/IP; post-auth JWT `sub` keying, `X-RateLimit-*` & `Retry-After`, fail-open Redis) |
| **Bonus #2** Surge-Aware Dispatch | Flag-gated | `SURGE_DISPATCH_ENABLED=false` (`0.02°` grid cells, `clamp(demand/max(1,supply), 1.0, 3.0)` cached 10s in Redis w/ SQL bbox fallback, score `distanceKm + activeOrderCount * 1.5 * surgeFactor`, `ADMIN`-only `GET /api/ops/surge`) |
| **Bonus #3** 2-Order Route Batching | Flag-gated | `BATCHING_ENABLED=false` (`capacity >= 2`, 1 active Order, restaurant `<= 1.5 km`, drop-off `<= 3.0 km`, detour `<= 2.0 km`, idle in 3 km preferred unless `surge_factor >= 2.0` or detour `< 0.5 km`, zero Flyway migration via `OrderEventWriter`, live batched ETA via `EtaResolver`) |
| **G1** Integration Tests | Added | `TomatoLiveIntegrationTests.java` (Testcontainers `postgres:16-alpine` & `redis:7-alpine`) |
| **G2** Concurrency Simulator | Added | `scripts/simulator.py` (100 moving riders, 300 orders over 2 min) |

---

## AI Support Tools (M7)

`POST /api/support/ask` executes these **4 exact read-only internal tools**:
1. `getOrderSnapshot`
2. `getOrderTimeline`
3. `getLiveTracking`
4. `classifyDelay`

Delay classification taxonomy: `NONE`, `PAYMENT_PENDING`, `RESTAURANT_PREP_DELAY`, `NO_RIDER_AVAILABLE` (requires `NOT hasPendingOffer`), `RIDER_OFFLINE`, `PICKUP_DELAY`, `TRANSIT_DELAY`.

---

## Payment Webhook Note (M6)

- Endpoint: `POST /api/payments/webhook`
- Header: `X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw_body>")>`
- Duplicate `id` (`event_id`) returns **`200 OK`** with `{"status": "already_processed"}` and performs zero state change.
- Set `PAYMENT_WEBHOOK_SECRET` on the host only — never commit real secrets.

---

## Live SSE Streaming

```bash
curl -N -H "Authorization: Bearer <JWT>" "https://<host>/api/orders/<ORDER_ID>/track"
# Browser EventSource fallback:
curl -N "https://<host>/api/orders/<ORDER_ID>/track?token=<JWT>"
```

Caddy is configured with `flush_interval -1` and redacts the `token` query parameter from access logs.

---

## Quick Start (Docker Compose)

```bash
cp .env.example .env
# Edit .env with strong POSTGRES_PASSWORD, JWT_SECRET (>= 32 bytes), PAYMENT_WEBHOOK_SECRET, and DOMAIN
chmod 600 .env
docker compose up -d --build
```

Verify health & docs:
```bash
curl -s http://localhost/actuator/health
# Open http://localhost/docs
```

---

## Testing & Simulator

### Unit Tests (no Docker required)
```bash
./mvnw -q -Dtest=OrderStateMachineTest,WebhookSignatureVerifierTest,EtaCalculatorTest,DelayClassifierTest test
```

### Full Test Suite (requires Docker for Testcontainers)
```bash
./mvnw test
```

### Load & Concurrency Simulator (G2)
Requires `ENABLE_EVAL_HOOKS=true` and `PAYMENT_WEBHOOK_SECRET` matching the running server:
```bash
PAYMENT_WEBHOOK_SECRET="<secret>" python3 scripts/simulator.py \
  --base-url https://<host> \
  --riders 100 \
  --orders 300 \
  --duration 120
```
