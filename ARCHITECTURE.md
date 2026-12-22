# Tomato Live — System Architecture

> **Goal:** Order dispatch and live tracking backend for **50,000 orders/day** in one city, surviving a **100-rider / 300-order-in-2-minute** concurrency burst with zero double-assignment, strict rider capacity safety, sub-second rider location pings, real-time SSE tracking with ETA, signed payment webhooks, and grounded AI support.
>
> **Decision Record:** Charted via Wayfinder map [`PriyamJaiswal/wdaxz#1`](https://github.com/PriyamJaiswal/wdaxz/issues/1) (issues `#2`–`#8`).

---

## 1. High-Level Architecture

A **single Java 21 + Spring Boot 4.1.4 modular monolith** deployed via Docker Compose on an **AWS EC2 `t4g.medium`** (`ap-south-1`, ARM64 Graviton2, 4 GiB RAM) behind **Caddy** for auto-HTTPS and unbuffered SSE streaming.

```mermaid
flowchart LR
    Clients["Customers / Restaurants / Riders / Graders"] -->|"HTTPS + SSE"| Caddy["Caddy 2 Reverse Proxy\n(flush_interval -1, auto-TLS)"]
    Caddy -->|"HTTP/1.1"| App["Spring Boot 4.1.4 (Java 21 VT)\nModular Monolith"]

    subgraph Modules["Core Modules (Single Deployable)"]
        API["REST API + OpenAPI (/docs)\nNimbus JWT RBAC"]
        Pay["Payment Webhook Verifier\n(Raw-body HMAC-SHA256)"]
        Loc["Location Ingestion\n(5s pings, DB throttle)"]
        Disp["Async Dispatch Worker\n(SKIP LOCKED + Timeout Sweep)"]
        SSE["SSE Realtime Gateway\n(SseEmitter + EtaCalculator)"]
        AI["AI Support (M7)\n(4 read-only tools + fallback)"]
    end

    App --- Modules
    App <-->|"JDBC / HikariCP (max 15)\nFOR NO KEY UPDATE + SKIP LOCKED"| PG[("PostgreSQL 16\nSource of Truth & Dispatch Queue")]
    App <-->|"Lettuce\nGEO, ZSET, Pub/Sub, Lua"| Redis[("Redis 7 (AOF)\nHot Geo Index & Fan-out")]
    AI -.->|"Optional HTTP (5s timeout)\nNo @Transactional held"| LLM["OpenAI-Compatible LLM"]
```

### Why a Modular Monolith + Postgres + Redis?
- **Strong consistency where money and assignment live:** PostgreSQL guarantees atomic transitions, strict locking, idempotency, and zero dual-write split-brain between order state and dispatch queue.
- **Fast ephemeral state where writes are hot:** Redis absorbs 5s location pings, `GEO` radius searches, `60s` offline sweeps, and SSE Pub/Sub fan-out without thrashing PostgreSQL.
- **Operational simplicity for a 5-day build & 6-week uptime:** One deployable, one Compose file, zero microservice network hops or distributed 2PC.

---

## 2. Stack & Verified Spring Boot 4.1.4 Constraints

| Layer | Choice | Notes |
| :--- | :--- | :--- |
| Runtime | Java 21 (`spring.threads.virtual.enabled=true`) | Cheap concurrent SSE & I/O; never hold JDBC during SSE/LLM |
| Framework | Spring Boot `4.1.4` | Ships **Jackson 3** (`tools.jackson.*:3.1.9`) & Hibernate `7.4.18` |
| JWT / Security | `spring-boot-starter-oauth2-resource-server` | Nimbus JOSE/JWT — avoids dual-Jackson conflict from `jjwt-jackson` |
| OpenAPI | `springdoc-openapi-starter-webmvc-ui:3.3.0` | Swagger UI at `/docs`; `GET /` redirects `302` to `/docs` |
| Database | PostgreSQL `16-alpine` + Flyway | Immutable `V1__init.sql`; `BigDecimal` for all money |
| Cache / Geo | Redis `7-alpine` (`appendonly yes`) | GEO, `ZSET` heartbeats, Lua sweeps, Pub/Sub |
| Tests | Testcontainers `2.0.5` | Pin `postgres:16-alpine` & `redis:7-alpine` (never `:latest`) |
| Proxy / TLS | Caddy `2` | Auto-HTTPS, `flush_interval -1`, query-string log redaction |

---

## 3. Core Data Model

Full SQL lives in [`docs/V1__init.sql`](docs/V1__init.sql). Key tables and hard constraints:

- **`users`**: UUID PK, `role` (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), partial unique `LOWER(email)` (`password_hash = NULL` allowed for `/api/eval/actors`).
- **`restaurants`**: 1:1 with `users(id)`, `lat`/`lng` bounds CHECK.
- **`riders`**: 1:1 with `users(id)`, `capacity`, `active_order_count`, `is_online`, `last_ping_at`, and hard **`CONSTRAINT chk_rider_capacity CHECK (active_order_count <= capacity)`**.
- **`orders`**: status, `payment_status`, `total` (`NUMERIC(10,2)`), pickup/drop coords, monotonic **`version BIGINT`** (SSE ordering), `dispatch_attempts`, `next_dispatch_at`, timestamps, partial index `idx_orders_dispatch_queue WHERE status = 'READY' AND assigned_rider_id IS NULL`.
- **`order_events`**: append-only audit timeline (`ORDER_CREATED`, `STATUS_CHANGED`, `PAYMENT_SUCCEEDED`, `PAYMENT_AFTER_CANCEL`, `OFFER_CREATED`, `OFFER_ACCEPTED`, `OFFER_EXPIRED`, `OFFER_CANCELLED`).
- **`dispatch_offers`**: `status` (`PENDING`, `ACCEPTED`, `EXPIRED`, `CANCELLED`), `expires_at`, and hard **`uq_one_active_offer_per_order`** partial unique index `WHERE status IN ('PENDING', 'ACCEPTED')`.
- **`idempotency_keys`**: PK `(actor_id, endpoint, idempotency_key)` + canonical request `request_hash` (SHA-256) + saved HTTP status & JSON response.
- **`payment_events`**: PK `event_id` + `outcome` (`PROCESSED`, `PAYMENT_AFTER_CANCEL`, `REJECTED_AMOUNT_MISMATCH`, `IGNORED`) for idempotent webhook processing & audit.

---

## 4. Concurrency-Safe Dispatch (M4)

### Queue & Wakeup
- **Durable queue:** PostgreSQL `orders` table queried via partial index `idx_orders_dispatch_queue` using **`FOR NO KEY UPDATE SKIP LOCKED`**.
- **Low-latency wakeup:** After the `ACCEPTED -> READY` commit (`afterCommit`), publish to Redis Pub/Sub channel **`dispatch:nudge`**. Dispatch workers wake immediately and also run a short fallback poll (250–500 ms) so dropped Pub/Sub messages never strand an order.
- **No dual-write:** Enqueueing an order for dispatch happens in the exact same DB transaction that marks it `READY`.

### Global Lock Order (Deadlock Prevention)
Every mutating transaction touching dispatch state acquires row locks in one strict order using `SELECT ... FOR NO KEY UPDATE`:

```text
1. orders  →  2. dispatch_offers  →  3. riders
```

### Hard Invariants
1. **Zero double-assignment:** Enforced by lock order + `uq_one_active_offer_per_order` partial unique index + checking `assigned_rider_id IS NULL`.
2. **Zero over-capacity:** Enforced by locking the `riders` row before incrementing `active_order_count` + `chk_rider_capacity` DB CHECK constraint.
3. **Wall-clock expiry fencing:** Every timeout comparison uses PostgreSQL **`clock_timestamp()`** (never `now()` / transaction-start time).

### Candidate Selection & Offer Lifecycle
1. Worker claims a `READY`, unassigned order with `next_dispatch_at <= clock_timestamp()` via `SKIP LOCKED`.
2. Queries Redis GEO in expanding rings: **`3 km → 7 km → 15 km`**.
   - Filters to riders with `is_online = TRUE` and `active_order_count < capacity`.
   - Applies a **60s expired-offer cooldown** per `(order_id, rider_id)`, falling back to cooled-down riders only if no other eligible rider is in range.
   - Sorts candidates by **distance ascending**, then **`active_order_count` ascending**.
   - Falls back to a PostgreSQL **Haversine** query if Redis GEO is empty or unavailable.
3. Inserts `dispatch_offers` row with `status = 'PENDING'` and `expires_at = clock_timestamp() + interval '30 seconds'`.
4. **Accept (`POST /api/riders/:id/offers/:offerId/accept`):**
   - Locks `orders → dispatch_offers → riders`.
   - Requires `offer.status = 'PENDING' AND offer.expires_at > clock_timestamp()` — late accepts immediately return **`409 Conflict` (`OFFER_EXPIRED`)** even before the sweeper ticks.
   - Allows accept if the rider's `is_online` just flipped `false` across the 60s boundary (as long as the offer is unexpired and rider has capacity); still refreshes `rider:active_orders:<id>` after commit so tracking resumes immediately on the next ping.
   - Atomically sets `offer.status = 'ACCEPTED'`, `order.assigned_rider_id = rider.id`, increments `rider.active_order_count`, bumps `order.version`, logs `OFFER_ACCEPTED`, and publishes SSE update after commit.
5. **Timeout Sweeper (every ~1s):**
   - Finds `PENDING` offers with `expires_at <= clock_timestamp()` via `idx_offers_expiry`, locks in global order, marks `EXPIRED`, sets `order.next_dispatch_at = clock_timestamp()` (immediate retry), and emits `dispatch:nudge`.

---

## 5. High-Frequency Rider Locations & Offline Sweep (M3)

- **Hot path (`POST /api/riders/:id/location`):**
  1. Single **pipelined Redis write**: `GEOADD riders:geo <lng> <lat> <rider_id>` + `ZADD riders:last_seen <now_ms> <rider_id>`.
  2. **Throttled DB write:** `SET rider:db_sync:<rider_id> 1 NX EX 25`. Only the winning ping every 25s updates `riders.last_lat/last_lng/last_ping_at/is_online = true` in Postgres. On DB exception, immediately **`DEL rider:db_sync:<rider_id>`** so the next ping retries.
  3. **Live tracking fan-out:** Reads `rider:active_orders:<rider_id>` (refreshed every 30s) and publishes rider position + recomputed ETA to each active order's Redis Pub/Sub channel.
- **60s Offline Sweep (every ~5s):**
  - Atomic **Redis Lua script** pops riders with `riders:last_seen < now_ms - 60000` and removes them from `riders:geo`.
  - Postgres guard updates `is_online = FALSE WHERE id = ANY(...) AND last_ping_at < clock_timestamp() - interval '60 seconds'` — safe because the 25s DB throttle is strictly less than the 60s offline threshold.
- **Startup warm-up:** Loads recently active riders from Postgres into Redis using **`ZADD GT`** so newer live pings are never overwritten.

---

## 6. Realtime SSE Live Tracking & ETA (M5)

- **Endpoint:** `GET /api/orders/:id/track` (`text/event-stream`).
- **Headers & proxy safety:** `X-Accel-Buffering: no`, `Cache-Control: no-cache, no-transform`, `text/event-stream` excluded from gzip compression, Caddy `flush_interval -1`.
- **Emitter lifecycle:** `SseEmitter(0L)` + `spring.mvc.async.request-timeout: 86400000`, `DispatcherType.ASYNC` and `ERROR` permitted in Security config, **`15s` `: keep-alive` comment** to stay well below proxy/NAT idle timeouts.
- **Zero-gap snapshot-then-stream:**
  1. Subscribe to Redis Pub/Sub channel `order:track:<id>` **first** and buffer incoming events.
  2. Read current order snapshot (`status`, `version`, rider coords, ETA) from Postgres and release the JDBC connection immediately.
  3. Emit snapshot, then drain only buffered events with `version > snapshot.version`, then switch to direct streaming.
- **Backpressure:** Each emitter is wrapped in an `EmitterHandle` guarded by a **`ReentrantLock`** with a **latest-pending location slot** so slow clients never block Pub/Sub publisher threads.
- **ETA (`EtaCalculator`):** Deterministic Haversine model using configurable urban speed (**`25 km/h`** default) — `rider → restaurant → customer` before `PICKED_UP`, `rider → customer` after `PICKED_UP`, plus a prep-time buffer before `READY`.

---

## 7. Security & Payment Webhooks (M1, M6)

- **JWT Auth:** Nimbus JOSE/JWT (`spring-boot-starter-oauth2-resource-server`). `POST /api/eval/actors` (behind `ENABLE_EVAL_HOOKS=true`) creates actors with `password_hash = NULL`.
- **SSE Query Token:** Accepts both `Authorization: Bearer <token>` and `?token=<jwt>` (for browser `EventSource`); Caddy access logs redact query strings.
- **Ownership before State:** Always return `403 Forbidden` for unauthorized actors before checking state preconditions (`409 Conflict`).
- **HMAC-SHA256 Webhook (`POST /api/payments/webhook`):**
  - Verifies **raw request bytes** against `X-Signature: t=<unix>,v1=<hex>`.
  - Constant-time comparison (`MessageDigest.isEqual`) across all `v1=` signatures.
  - Rejects stale/future timestamps where `|now - t| > 300s` (`401 Unauthorized`).
  - Same-tx dedup via `payment_events(event_id)`: duplicate returns **`200 OK` (`already_processed`)** with zero state change.
  - `amount_mismatch` (`data.amount != orders.total`): records `REJECTED_AMOUNT_MISMATCH` and returns **`400 AMOUNT_MISMATCH`**, keeping `payment_status = 'PENDING'`.
  - Payment arriving after `CANCELLED`: records `PAYMENT_AFTER_CANCEL` audit event without resurrecting the order.

---

## 8. AI Support (M7) & Flag-Gated Bonus (+30 pts)

### AI Support (`POST /api/support/ask`)
- Executes **4 exact read-only internal tools**: `getOrderSnapshot`, `getOrderTimeline`, `getLiveTracking`, `classifyDelay`.
- **No `@Transactional`** is ever held around external LLM HTTP calls.
- Optional OpenAI-compatible HTTP client (`LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL`, **5s timeout**) with a **strict grounding verifier** (ensures the response never contradicts or invents an `OrderStatus`).
- **Automatic deterministic fallback** whenever `LLM_API_KEY` is unset, times out, or fails.
- **`DelayClassifier`** taxonomy: `NONE`, `PAYMENT_PENDING`, `RESTAURANT_PREP_DELAY`, `NO_RIDER_AVAILABLE` (requires `NOT hasPendingOffer`), `RIDER_OFFLINE`, `PICKUP_DELAY`, `TRANSIT_DELAY`. Also exposed via admin-only `GET /api/ops/delays`.

### Bonus Extensions (All Flag-Gated)
1. **Rate limiting** (`RATE_LIMIT_ENABLED`, default `false` until G2 passes live): 4 tiered Redis Lua sliding-window buckets (`AUTH` 20/min IP, `SUPPORT` 20/min Actor, `LOCATION` 120/min Actor, `DEFAULT` 120/min Actor/IP), post-auth verified JWT `sub` keying, `X-RateLimit-*` headers + dynamic `Retry-After`, exempt health/docs/webhook/SSE/`eval/actors`, fail-open Redis.
2. **Surge-aware dispatch** (`SURGE_DISPATCH_ENABLED`, default `false`): `0.02°` (~2.2 km) grid cells, `surge_factor = clamp(demand / max(1, supply), 1.0, 3.0)` cached 10s in Redis (SQL bounding-box fallback on miss/error), scoring `distanceKm + (activeOrderCount * 1.5 * surgeFactor)`, `ADMIN`-only `GET /api/ops/surge`; `Order.total` unchanged.
3. **2-order route batching** (`BATCHING_ENABLED`, default `false`): allows riders with `capacity >= 2` holding 1 `READY`/`PICKED_UP` order to receive a second order from a nearby restaurant (`<= 1.5 km`), aligned drop-offs (`<= 3.0 km`), and detour `<= 2.0 km` (idle riders in 3 km preferred unless `surge_factor >= 2.0` or detour `< 0.5 km`); co-assigned `batched_with_order_id` logged via `OrderEventWriter` (no V2 migration); nearest-next-stop batched ETA wired via `EtaResolver`.

---

## 9. AWS Runtime Architecture & Capacity Math

### Deployment Topology (`ap-south-1`, Mumbai)
- **Compute:** Single **EC2 `t4g.medium`** (ARM64 Graviton2, 2 vCPU, 4 GiB RAM, 30 GB `gp3` EBS, Elastic IP) — **~$30–$31 for 6 weeks** (covered by new AWS Free Tier credits).
- **Docker Compose services:** `app` (linux/arm64), `postgres:16-alpine`, `redis:7-alpine`, `caddy:2`, all with `restart: unless-stopped`.
- **Why not App Runner:** Hard **120-second total HTTP timeout** breaks persistent SSE streams.
- **Why not ECS + RDS + ElastiCache + ALB:** ~$111–$156 for 6 weeks + much slower setup during a 5-day sprint.
- **Secrets & Backups:** Root-owned host `.env` (`chmod 600`, never in git; optional SSM Parameter Store Standard upgrade) + nightly `pg_dump | gzip` cron.

### 4 GiB Memory & Pool Budget
| Component | Allocation |
| :--- | :--- |
| Spring Boot 4 JVM | `-Xms512m -Xmx1536m` (virtual threads enabled) |
| PostgreSQL 16 | `shared_buffers=256MB`, `max_connections=100` |
| Redis 7 | `maxmemory 256mb`, `appendonly yes` |
| HikariCP | `maximum-pool-size=15` (never held during SSE/LLM) |
| Caddy + Docker + OS | ~1.5–1.9 GiB headroom |

### Capacity Math (50k Orders/Day vs Grader Burst)
- **Steady-state (50k orders/day):** ~0.58 orders/sec average; at 5× dinner peak ≈ **3 orders/sec**.
- **Grader burst (300 orders / 100 riders in 2 min):** **2.5 orders/sec** dispatch, **20 location pings/sec** (100 riders / 5s).
- **Postgres write rate for locations:** With 25s DB throttle (`SET NX EX 25`), 100 riders generate only **~4 writes/sec** (vs 20/sec unthrottled); at 1,000 riders only ~40 writes/sec.
- **Redis GEO throughput:** Single-node Redis handles >50,000 `GEOADD`/`GEOSEARCH` ops/sec easily — >2,000× headroom.

---

## 10. Key Trade-Offs

| Decision | Trade-Off Chosen | Future Scale-Out Path |
| :--- | :--- | :--- |
| Single EC2 vs managed RDS/ElastiCache | Cheaper (~$30 vs $150), faster setup, single point of failure | Move to RDS Postgres + ElastiCache Valkey + multi-AZ ECS behind ALB |
| Postgres `SKIP LOCKED` vs SQS/Kafka | Zero dual-write, atomic enqueue, simpler ops | City-level sharding + transactional outbox + Kafka/SQS |
| Haversine ETA vs OSRM/Mapbox | Zero external latency/quota risk, deterministic | Road-network routing with traffic cache |
| Query-param JWT on SSE | Works with browser `EventSource`; mitigated by Caddy log redaction | Short-lived opaque SSE session ticket exchanged via `POST` |
| 25s DB location throttle | Slight Postgres lag (< 25s) on cold restart | Still strictly safe for 60s offline sweep; tune interval per fleet size |
