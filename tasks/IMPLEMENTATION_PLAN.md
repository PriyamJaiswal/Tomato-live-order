# Tomato Live — 5-Day Implementation Plan (Dec 23–27, 2026)

> **Deadline:** Sunday, **27 Dec 2026, 11:59 PM IST**  
> **Live uptime required through:** **31 Jan 2027**  
> **Architecture:** [`ARCHITECTURE.md`](../ARCHITECTURE.md) | **Contracts:** [`docs/API_SPEC.md`](../docs/API_SPEC.md) | **Schema:** [`docs/V1__init.sql`](../docs/V1__init.sql)

---

## Pre-Code Gate (Verified)
- [x] Official assignment page verified verbatim — test hooks, webhook header format, and flexible payloads match [`docs/API_SPEC.md`](../docs/API_SPEC.md).
- [ ] Confirm zero secrets in git history before every push: `git log -p -S whsec_` returns empty.

---

## Ordered Schedule (Vertical Slices, Small Daily Commits)

### Day 1 — Dec 23: Foundation, Auth, Orders & Webhooks (M1, M2, M6)
1. **Deps & Config:** Add `spring-boot-starter-oauth2-resource-server` (Nimbus JWT — **no `jjwt-jackson`**), `springdoc-openapi-starter-webmvc-ui:3.3.0`; configure `application.yaml` (virtual threads, HikariCP `15`, `forward-headers-strategy: framework`, `async.request-timeout: 86400000`); pin Testcontainers images to `postgres:16-alpine` and `redis:7-alpine`.
2. **Database Migration:** Copy `docs/V1__init.sql` to `src/main/resources/db/migration/V1__init.sql`; verify Flyway boots cleanly against Testcontainers Postgres.
3. **Auth, RBAC & Uniform Errors (M1):** Nimbus HS256 JWT encoder/decoder, `/api/auth/register` (blocks `ADMIN`), `/api/auth/login`, `POST /api/eval/actors` (gated by `ENABLE_EVAL_HOOKS=true`, `password_hash = NULL`), global `@RestControllerAdvice` + Security handlers returning `{"error": {"code", "message", "details"}}`, Swagger UI at `/docs` + `GET /` `302` redirect.
4. **Orders, Idempotency & State Machine (M2):** `POST /api/orders` (insert-first SHA-256 idempotency, `422` mismatch), `GET /api/orders/:id` (`403`-before-`409`), `POST /api/orders/:id/status` (legal transitions + `PAID` required before `ACCEPTED` + safe `READY` cancel).
5. **Payment Webhooks (M6):** Raw-body HMAC-SHA256 `X-Signature` verifier (`|now - t| <= 300s`, constant-time compare over all `v1=` values), `payment_events` dedup (`200 already_processed`), `400 AMOUNT_MISMATCH` keeps `PENDING`, `PAYMENT_AFTER_CANCEL` audit event.

### Day 2 — Dec 24: Locations, Async Dispatch & AWS Live Deploy (M3, M4)
6. **Rider Locations & Offline Sweep (M3):** Pipelined Redis `GEOADD` + `ZADD riders:last_seen`, `SET rider:db_sync:<id> 1 NX EX 25` DB throttle (`DEL` on DB failure), atomic Lua 60s offline sweep with Postgres `last_ping_at` guard, startup `ZADD GT` warm-up.
7. **Async Dispatch Worker (M4):** Postgres `SKIP LOCKED` queue + Redis `dispatch:nudge` Pub/Sub wakeup, global lock order `orders -> dispatch_offers -> riders` (`FOR NO KEY UPDATE`), `3->7->15 km` GEO rings w/ Haversine fallback, 60s expired-offer cooldown w/ fallback, 30s timeout sweeper (`clock_timestamp()`), `GET /api/riders/:id/offers`, `POST /api/riders/:id/offers/:offerId/accept` (atomic late-accept `409 OFFER_EXPIRED`, offline-boundary accept allowed).
8. **First AWS Deployment (Checkpoint!):** Provision EC2 `t4g.medium` (`ap-south-1`), Docker Compose (`app`, `postgres:16-alpine`, `redis:7-alpine`, `caddy:2` with `flush_interval -1` & query-string log redaction), host-only `.env` (`chmod 600`), Elastic IP + TLS, nightly `pg_dump` cron. Smoke-test `/docs` and `/api/eval/actors` over HTTPS.

### Day 3 — Dec 25: SSE Live Tracking, ETA & AI Support (M5, M7)
9. **SSE Live Tracking & ETA (M5):** `GET /api/orders/:id/track` (`SseEmitter(0L)`, Bearer or `?token=`, Redis Pub/Sub fan-out, monotonic `orders.version` snapshot-then-stream buffer, `EmitterHandle` w/ `ReentrantLock` + latest-pending slot, `15s` `: keep-alive`, `X-Accel-Buffering: no`, exclude gzip), `EtaCalculator` (`25 km/h` Haversine + prep buffer). Verify streaming live through Caddy (no buffering, survives > 120s).
10. **AI Support & Delay Classifier (M7):** `DelayClassifier` (`NONE`, `PAYMENT_PENDING`, `RESTAURANT_PREP_DELAY`, `NO_RIDER_AVAILABLE` w/ `NOT hasPendingOffer`, `RIDER_OFFLINE`, `PICKUP_DELAY`, `TRANSIT_DELAY`), 4 exact read-only tools (`getOrderSnapshot`, `getOrderTimeline`, `getLiveTracking`, `classifyDelay`), optional OpenAI-compatible HTTP client (5s timeout, no `@Transactional`) + grounding verifier + deterministic fallback, `POST /api/support/ask`, optional admin `GET /api/ops/delays`.

### Day 4 — Dec 26: Tests (G1), Simulator (G2) & Bonus #1–#2
11. **Integration Test Suite (G1):** Testcontainers ITs covering:
    - Parallel dispatch race (multiple workers, 1 order → exactly 1 active offer)
    - Capacity race (1 rider w/ `capacity = 2`, 10 concurrent accepts → at most 2 succeed, 0 CHECK failures)
    - Post-timeout accept race (`clock_timestamp()` expiry → `409 OFFER_EXPIRED`)
    - Webhook forgery, stale timestamp (`> 300s`), duplicate replay (`200`), and `AMOUNT_MISMATCH` (`400`)
    - Illegal transitions, `403`-before-`409`, and idempotency hash mismatch (`422`)
    - SSE snapshot + live update + ETA delivery
12. **Simulator Script (G2):** `scripts/simulator.py` spawning **100 moving riders** and **300 orders in 2 minutes** (exceeds brief's 200/100 target and matches grader load). Asserts zero double-assignment, zero over-capacity, valid state timelines, and healthy p95 dispatch latency against **live AWS URL**.
13. **Bonus #1 & #2 (if core + G1/G2 green):**
    - **Rate limiting** (`RATE_LIMIT_ENABLED`, Redis Lua sliding window, `429` + `Retry-After`) — enable live only after `simulator.py` passes with it on.
    - **Surge-aware dispatch** (`SURGE_DISPATCH_ENABLED`, zone demand/supply scoring factor).

### Day 5 — Dec 27: Optional Bonus #3, Docs & Final Verification
14. **Bonus #3 (only if buffer allows):** `BATCHING_ENABLED` (2-order route batching, same/nearby restaurant `<= 1.5 km`, drop-offs `<= 3 km`).
15. **Docs & Submission Polish:**
    - `README.md`: setup, `.env.example`, test logins (no real secrets), feature status table, SSE `curl -N` docs, exact 4 AI tool names, webhook `200` replay note, AI usage log.
    - Final incognito test of `https://<host>/docs`.
    - Run `git log -p -S whsec_` (must be empty).
    - Submit public GitHub repo + live link + 3-line summary before **11:59 PM IST**.

---

## Walkthrough Q&A Prep (20-min AI Interview)

1. **How do you prevent double assignment?**
   - Strict global lock order `orders -> dispatch_offers -> riders` with `SELECT ... FOR NO KEY UPDATE`, `SKIP LOCKED` for dispatch workers, partial unique index `uq_one_active_offer_per_order`, and DB CHECK `chk_rider_capacity` (`active_order_count <= capacity`). Even if two workers race or bypass app checks, PostgreSQL refuses a second active offer or over-capacity rider.
2. **What happens when a rider accepts after the 30-second timeout?**
   - `acceptOffer` checks `status = 'PENDING' AND expires_at > clock_timestamp()` atomically inside the locked transaction — never relying on the sweeper having ticked yet. A late accept fails fast with `409 Conflict` (`OFFER_EXPIRED`). The sweeper marks expired offers `EXPIRED`, applies a 60s per-rider cooldown, and re-nudges `dispatch:nudge` so the next nearest rider gets the order.
3. **How do location writes scale?**
   - Every 5s rider ping hits Redis in one pipelined round-trip (`GEOADD` + `ZADD riders:last_seen`), keeping p99 latency sub-millisecond. Postgres writes are throttled per rider via `SET rider:db_sync:<id> 1 NX EX 25` (deleting the key on DB failure), cutting DB write volume by **5×** (100 riders = ~4 writes/sec). Offline detection runs atomically via a Redis Lua script with a Postgres `last_ping_at < clock_timestamp() - interval '60 seconds'` guard.
