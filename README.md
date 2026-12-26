# TomatoLive

Real-time food order dispatch, live SSE tracking, HMAC-verified payment webhooks, and grounded AI support backend built with **Java 21 + Spring Boot 4.1.4 + PostgreSQL 16 + Redis 7**.

**Docs:** [ARCHITECTURE.md](ARCHITECTURE.md) · [API Spec](docs/API_SPEC.md) · [Glossary](GLOSSARY.md) · [Schema (`V1__init.sql`)](src/main/resources/db/migration/V1__init.sql) · [Swagger UI (`/docs`)](docs/API_SPEC.md)

> **Live deployment:** [https://tomatolive-priyam.duckdns.org](https://tomatolive-priyam.duckdns.org) · **Swagger UI:** [https://tomatolive-priyam.duckdns.org/docs](https://tomatolive-priyam.duckdns.org/docs) *(auto-HTTPS via Caddy + Let's Encrypt; `GET /` redirects `302` to `/docs`)*

---

## End-to-End Workflow

```mermaid
flowchart LR
    C["Customer"] -->|"POST /api/orders\nIdempotency-Key"| O["Order (PLACED)\npayment: PENDING"]
    PGW["Payment Provider"] -->|"POST /api/payments/webhook\nHMAC-SHA256 X-Signature"| O
    O -->|"payment_status = PAID"| R["Restaurant\nACCEPTED -> READY"]
    R -->|"afterCommit\ndispatch:nudge"| D["Async Dispatch Worker\nSKIP LOCKED + 3->7->15km GEO"]
    D -->|"30s DispatchOffer\nclock_timestamp()"| RI["Rider\nPOST .../accept"]
    RI -->|"Lock: orders -> offers -> riders\nactive_order_count <= capacity"| TR["SSE /api/orders/:id/track\nSnapshot + Live ETA"]
    RI -->|"5s LocationPing\nRedis GEO + 25s DB throttle"| TR
    C -->|"POST /api/support/ask"| AI["AI Support (M7)\n4 Read-Only Tools + Fallback"]
```

### Order Lifecycle & Guardrails

```mermaid
stateDiagram-v2
    [*] --> PLACED: POST /api/orders (CUSTOMER)
    PLACED --> ACCEPTED: RESTAURANT (requires PAID)
    ACCEPTED --> READY: RESTAURANT (enqueues dispatch)
    READY --> PICKED_UP: Assigned RIDER
    PICKED_UP --> DELIVERED: Assigned RIDER (releases capacity)
    PLACED --> CANCELLED: CUSTOMER / RESTAURANT / ADMIN
    ACCEPTED --> CANCELLED: CUSTOMER / RESTAURANT / ADMIN
    READY --> CANCELLED: Cancels active offer & releases capacity
    DELIVERED --> [*]
    CANCELLED --> [*]
```

---

## Feature Status

| Module | Status | Notes |
| :--- | :--- | :--- |
| **M1** Auth, RBAC & Uniform Errors | Implemented | Nimbus HS256 JWT, `/api/auth/register` (blocks `ADMIN`), `/api/auth/login`, flag-gated `/api/eval/actors`, uniform `{"error":{"code","message","details"}}` envelope |
| **M2** Orders, Idempotency & State Machine | Implemented | Insert-first SHA-256 `Idempotency-Key` (`422 IDEMPOTENCY_KEY_REUSED` on payload mismatch), `403`-before-`409`, `PAID` before `ACCEPTED`, safe `READY` cancel |
| **M3** Rider Locations & Offline Sweep | Implemented | Pipelined Redis `GEOADD` + `ZADD riders:last_seen`, 25s Postgres throttle (`DEL` on failure), atomic Lua 60s offline sweep w/ batched `UPDATE ... WHERE id = ANY(?)`, startup `ZADD GT` warm-up |
| **M4** Async Dispatch Worker | Implemented | Postgres `SKIP LOCKED` queue + `dispatch:nudge` Pub/Sub wakeup, global lock order `orders -> dispatch_offers -> riders` (`FOR NO KEY UPDATE`), `3->7->15 km` GEO rings w/ Haversine fallback, 60s cooldown, 30s `clock_timestamp()` timeout sweeper |
| **M5** SSE Live Tracking & ETA | Implemented | `GET /api/orders/:id/track`, subscribe-first Redis Pub/Sub snapshot-then-stream buffer, `EmitterHandle` w/ `ReentrantLock` + latest-pending location slot, 15s `: keep-alive`, Haversine ETA (`25 km/h`) |
| **M6** Payment Webhooks | Implemented | Raw-body HMAC-SHA256 `X-Signature` (`|now - t| <= 300s`, constant-time compare over all `v1=` values), insert-first `payment_events` dedup (`200 already_processed`), `400 AMOUNT_MISMATCH`, `PAYMENT_AFTER_CANCEL` audit event |
| **M7** AI Support & Delay Classifier | Implemented | `POST /api/support/ask` + admin `GET /api/ops/delays`, exact 4 read-only tools, optional OpenAI-compatible HTTP client (5s timeout, no `@Transactional`), grounding check + deterministic fallback |
| **Bonus #1** Rate Limiting | Flag-gated (`false`) | `RATE_LIMIT_ENABLED`: 4 sliding-window Redis Lua tiers (`AUTH` 20/min IP, `SUPPORT` 20/min Actor, `LOCATION` 120/min Actor, `DEFAULT` 120/min Actor/IP), post-auth JWT `sub` keying, `X-RateLimit-*` + dynamic `Retry-After`, fail-open |
| **Bonus #2** Surge-Aware Dispatch | Flag-gated (`false`) | `SURGE_DISPATCH_ENABLED`: `0.02°` grid cells, `clamp(demand/max(1,supply), 1.0, 3.0)` cached 10s in Redis w/ SQL bbox fallback, score `distanceKm + activeOrderCount * 1.5 * surgeFactor`, `ADMIN`-only `GET /api/ops/surge` |
| **Bonus #3** 2-Order Route Batching | Flag-gated (`false`) | `BATCHING_ENABLED`: `capacity >= 2`, 1 active Order, restaurant `<= 1.5 km`, drop-off `<= 3.0 km`, detour `<= 2.0 km`, idle in 3 km preferred unless `surge_factor >= 2.0` or detour `< 0.5 km`, zero Flyway migration (`OrderEventWriter`), live batched ETA (`EtaResolver`) |
| **G1** Integration Tests | Passing | **22 / 22** tests green (unit + Testcontainers `postgres:16-alpine` & `redis:7-alpine`, including combined all-3-flags IT) |
| **G2** Load Simulator | Added | `scripts/simulator.py` (100 moving riders, 300 orders over 2 min) |

---

## Required Endpoints

| Method | Endpoint | Role / Auth | Purpose |
| :--- | :--- | :--- | :--- |
| `GET` | `/` | Public | `302` redirect to `/docs` (Swagger UI) |
| `GET` | `/docs` | Public | Interactive OpenAPI / Swagger UI |
| `GET` | `/actuator/health` | Public | Liveness / health check |
| `POST` | `/api/auth/register` | Public | Register `CUSTOMER`, `RESTAURANT`, or `RIDER` (`ADMIN` blocked) |
| `POST` | `/api/auth/login` | Public | Obtain HS256 JWT bearer token |
| `POST` | `/api/eval/actors` | Flag-gated (`ENABLE_EVAL_HOOKS=true`) | Provision test riders, restaurants, and customers with JWTs |
| `POST` | `/api/orders` | `CUSTOMER` | Create order (requires `Idempotency-Key` header) |
| `GET` | `/api/orders/:id` | Owner / Assigned Rider / `ADMIN` | Fetch order snapshot + live `eta_seconds` |
| `POST` | `/api/orders/:id/status` | Role-gated per transition | Advance or cancel order (`403` checked before `409`) |
| `GET` | `/api/orders/:id/track` | Owner / Assigned Rider / `ADMIN` | SSE live stream (`Bearer` or `?token=<jwt>`) |
| `POST` | `/api/riders/:id/location` | Owning `RIDER` / `ADMIN` | Report 5s `LocationPing` (Redis GEO + throttled DB sync) |
| `GET` | `/api/riders/:id/offers` | Owning `RIDER` / `ADMIN` | List unexpired `PENDING` dispatch offers |
| `POST` | `/api/riders/:id/offers/:offerId/accept` | Owning `RIDER` / `ADMIN` | Atomically accept offer (`409 OFFER_EXPIRED` after 30s) |
| `POST` | `/api/payments/webhook` | HMAC `X-Signature` | Verify & process payment event (`200 already_processed` on replay) |
| `POST` | `/api/support/ask` | `CUSTOMER` (own) / `ADMIN` | Grounded AI support answer using 4 read-only tools |
| `GET` | `/api/ops/delays` | `ADMIN` | Active orders grouped by `DelayReason` |
| `GET` | `/api/ops/surge` | `ADMIN` | Active `0.02°` zone demand/supply & `surge_factor` |

---

## AI Support Tool Names (Exact)

`POST /api/support/ask` calls these **4 exact read-only internal tools** (never holds `@Transactional` during external LLM HTTP calls, 5s timeout, automatic deterministic fallback when `LLM_API_KEY` is blank or fails):

1. `getOrderSnapshot`
2. `getOrderTimeline`
3. `getLiveTracking`
4. `classifyDelay`

`DelayReason` taxonomy: `NONE`, `PAYMENT_PENDING`, `RESTAURANT_PREP_DELAY`, `NO_RIDER_AVAILABLE` *(strictly requires `NOT hasPendingOffer`)*, `RIDER_OFFLINE`, `PICKUP_DELAY`, `TRANSIT_DELAY`.

---

## Payment Webhook Note (M6)

- Endpoint: `POST /api/payments/webhook`
- Required header: `X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw_body>")>`
- Tolerance: `|now - t| <= 300s` (constant-time compare over all `v1=` values).
- Replay behavior: duplicate `id` (`event_id`) returns **`200 OK`** with `{"status": "already_processed"}` and makes zero state changes.## AI Usage Log

AI tools were used as development assistants for architecture planning, code explanations, debugging, and documentation. All suggestions were reviewed and tested before being incorporated into the project.

| Area | AI Assistance | My Contribution | Verification |
|---|---|---|---|
| System Design | Discussed modular monolith architecture and component responsibilities. | Evaluated the design and structured the application packages. | Reviewed project structure and dependencies. |
| Error Handling | Explored a consistent JSON error response using ErrorCode, ApiException and GlobalExceptionHandler. | Implemented and reviewed the exception-handling classes. | Tested error responses using API requests. |
| Authentication | Used AI to understand JWT authentication and Spring Security configuration. | Integrated authentication components and reviewed the security flow. | Tested registration and login endpoints. |
| Database | Discussed PostgreSQL schema design and database configuration. | Configured database connectivity and reviewed the schema. | Verified database connectivity. |
| Docker | Used AI to understand Docker Compose services and container networking. | Configured the local application environment. | Verified running containers and application health. |
| Deployment | Discussed AWS EC2, RDS and Redis deployment architecture. | Evaluated deployment options and planned the infrastructure. | Deployment verification to be completed. |
| Documentation | Used AI to improve technical explanations and documentation structure. | Reviewed and edited the documentation. | Checked commands and configuration against the project. |

### AI Usage Principles
- AI-generated suggestions were not accepted blindly.
- Technical decisions were reviewed before implementation.
- Generated code was inspected and tested.
- AI was used to understand concepts, debug issues and improve development efficiency.
- Final implementation decisions and explanations are my responsibility.
- Amount mismatch: returns **`400 AMOUNT_MISMATCH`** and leaves `payment_status = PENDING`.
- Late payment on cancelled order: records `PAYMENT_AFTER_CANCEL` audit event without resurrecting the order.

---

## Live SSE Streaming (`curl -N`)

```bash
# Preferred: Authorization header
curl -N -H "Authorization: Bearer <JWT>" "https://tomatolive-priyam.duckdns.org/api/orders/<ORDER_ID>/track"

# Browser EventSource fallback: query token
curl -N "https://tomatolive-priyam.duckdns.org/api/orders/<ORDER_ID>/track?token=<JWT>"
```

Caddy sets `flush_interval -1` (no response buffering) and strips query strings from access logs so `?token=` JWTs are never logged.

---

## Setup & `.env.example`

```bash
cp .env.example .env
# Edit .env (use DOMAIN=:80 for local HTTP, or your domain name for auto-HTTPS via Caddy)
chmod 600 .env
docker compose up -d --build
```

Verify health & OpenAPI docs:
```bash
docker compose ps
curl -s http://localhost/actuator/health
# Open http://localhost/docs
```

### Environment Variables (see [`.env.example`](.env.example))

| Variable | Default / Required | Purpose |
| :--- | :--- | :--- |
| `DOMAIN` | `:80` (local) / domain (prod) | Caddy listener / auto-HTTPS domain |
| `POSTGRES_DB`, `POSTGRES_USER`, `POSTGRES_PASSWORD` | required | PostgreSQL 16 credentials |
| `JWT_SECRET` | required (`>= 32` bytes) | HS256 signing key (set host-only) |
| `PAYMENT_WEBHOOK_SECRET` | required | HMAC-SHA256 secret for `X-Signature` (never commit) |
| `ENABLE_EVAL_HOOKS` | `false` | Enables `POST /api/eval/actors` for grader/simulator |
| `LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL` | optional (`""`) | OpenAI-compatible LLM (empty = deterministic fallback) |
| `RATE_LIMIT_ENABLED` | `false` | Bonus #1 tiered Redis Lua rate limiter |
| `SURGE_DISPATCH_ENABLED` | `false` | Bonus #2 zone demand/supply surge scoring |
| `BATCHING_ENABLED` | `false` | Bonus #3 2-order route batching & batched ETA |

---

## Test Logins & Actor Provisioning

No real credentials or secrets are committed to this repo. Create test actors on any running instance in either of two ways:

### Option A — Standard Registration & Login
```bash
# 1. Register a customer (or RESTAURANT with lat/lng, or RIDER with lat/lng/capacity)
curl -s -X POST http://localhost/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Customer","email":"customer@demo.local","password":"demo-password-123","role":"CUSTOMER"}'

# 2. Register a restaurant
curl -s -X POST http://localhost/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Kitchen","email":"kitchen@demo.local","password":"demo-password-123","role":"RESTAURANT","lat":12.9716,"lng":77.5946}'

# 3. Login later to obtain a fresh JWT
curl -s -X POST http://localhost/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"customer@demo.local","password":"demo-password-123"}'
```

### Option B — Bulk Eval Hook (`ENABLE_EVAL_HOOKS=true`)
```bash
curl -s -X POST http://localhost/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":5,"restaurants":2,"customers":3,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```

---

## Testing & Load Simulator

### Automated Test Suite (Unit + Testcontainers ITs)
```bash
# Full suite (requires Docker; postgres:16-alpine + redis:7-alpine)
./mvnw test

# Unit tests only (no Docker required)
./mvnw -q -Dtest=OrderStateMachineTest,WebhookSignatureVerifierTest,EtaCalculatorTest,DelayClassifierTest,BonusLogicTest test
```

### Load & Concurrency Simulator (G2)
Requires `ENABLE_EVAL_HOOKS=true` and `PAYMENT_WEBHOOK_SECRET` matching the running server:
```bash
PAYMENT_WEBHOOK_SECRET="<secret>" python3 scripts/simulator.py \
  --base-url https://tomatolive-priyam.duckdns.org \
  --riders 100 \
  --orders 300 \
  --duration 120
```
Asserts **zero double-assignments**, **zero over-capacity events**, and prints dispatch `p50`/`p95` latency.

---

## AI Usage Log

AI tools were used as development assistants for architecture planning, code explanations, debugging, and documentation. All suggestions were reviewed and tested before being incorporated into the project.

| Area | AI Assistance | My Contribution | Verification |
| :--- | :--- | :--- | :--- |
| System Design | Discussed modular monolith architecture, dispatch locking, and flag-gated bonus extensions (`ARCHITECTURE.md` & Wayfinder maps). | Evaluated trade-offs, locked design decisions, and structured the application packages. | Reviewed project structure, dependencies, and domain terms in `GLOSSARY.md`. |
| Error Handling | Explored a consistent JSON error envelope using `ErrorResponse`, `ApiException`, and `GlobalExceptionHandler`. | Implemented and reviewed the exception-handling and security error handlers. | Tested error responses via unit and integration tests. |
| Authentication | Used AI to design HS256 JWT authentication (Nimbus JOSE/JWT) and Spring Security filter ordering for SSE and rate limiting. | Integrated auth, RBAC, and the `ENABLE_EVAL_HOOKS` actor endpoint and reviewed the security flow. | Tested register, login, `403`-before-`409`, and JWT token resolution. |
| Database & Dispatch | Discussed PostgreSQL `V1__init.sql` constraints, `SKIP LOCKED` dispatch, `clock_timestamp()` expiry fencing, and Redis GEO/Lua sweeps. | Configured Flyway, HikariCP, and concurrency-safe dispatch/location modules and reviewed the schema. | Verified with Testcontainers (`postgres:16-alpine` & `redis:7-alpine`, **22 / 22** tests passing). |
| Payments, SSE & AI Support | Explored raw-body HMAC-SHA256 verification, subscribe-first SSE buffering, and grounded 4-tool AI support with deterministic fallback. | Implemented and reviewed webhook dedup, live ETA resolution, and `DelayClassifier` logic. | Verified webhook replay/mismatch, ETA math, and 4 exact tool names via tests. |
| Docker | Used AI to understand multi-stage Docker builds, Docker Compose services, and Caddy unbuffered SSE proxying. | Configured `Dockerfile`, `docker-compose.yml`, `Caddyfile`, and `.env.example`. | Validated `docker compose config` and `caddy validate`. |
| Deployment | Discussed AWS EC2 (`t4g.medium`) hosting, memory budgets, TLS, and backup strategy. | Evaluated deployment options and planned the infrastructure. | Final live deployment and `simulator.py` verification to be completed. |
| Documentation | Used AI to draft technical explanations, Mermaid workflow diagrams, and README structure. | Reviewed and edited documentation for accuracy and clarity. | Checked commands, endpoints, tool names, and configuration against the project. |

### AI Usage Principles
- AI-generated suggestions were not accepted blindly.
- Technical decisions were reviewed before implementation.
- Generated code was inspected and tested.
- AI was used to understand concepts, debug issues, and improve development efficiency.
- Final implementation decisions and explanations are my responsibility.

### Live AWS Benchmark (`https://tomatolive-priyam.duckdns.org`)

| Run | Riders / Orders | Delivered | Errors | Double Assigns | Over-Capacity | Dispatch `p50` | Dispatch `p95` |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| Small | 10 / 20 (30s) | **20 / 20** | **0** | **0** | **0** | `2.67s` | `3.51s` |
| Full burst | 100 / 300 (120s) | **300 / 300** | **0** | **0** | **0** | `8.59s` | `13.92s` |

*(AI support `POST /api/support/ask` also verified live in `"mode": "llm"` with `"grounded": true`, all 4 exact tools called, and `403` ownership enforcement.)*

---

## Before You Submit Checklist

- [x] Repository is public with commits across the build window
- [x] Zero secrets in repository or git history
- [x] Live link ([https://tomatolive-priyam.duckdns.org/docs](https://tomatolive-priyam.duckdns.org/docs)) verified over HTTPS
- [x] `README.md` covers setup, `.env.example`, test logins, feature status, and AI usage log
- [x] `ARCHITECTURE.md` covers diagram, data model, and trade-offs
- [x] Required endpoints and exact 4 AI tool names match specification
