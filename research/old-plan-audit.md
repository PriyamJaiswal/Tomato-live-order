# Audit: `assignments/old-plan/` vs Round 2 Brief & Spring Boot 4.1.4

**Date:** 2026-12-22  
**Ticket:** Wayfinder #6 (`PriyamJaiswal/wdaxz#6`)  
**Primary Sources:**
- `/home/priyam/Documents/tomato/assignments/Tomato_Live_Round_2_Project_Brief.pdf` (3 pages)
- `/home/priyam/Documents/tomato/assignments/old-plan/` (`START_HERE.md`, `AGENTS.md`, `SYSTEM_DESIGN_V2.md`, `docs/V1__init.sql`, `docs/API_EXAMPLES.md`, `tasks/plan.md`, `tasks/todo.md`, `.env.example`)
- `/home/priyam/Documents/tomato/live/pom.xml`, `application.yaml`, `src/test/java/com/tomato/live/TestcontainersConfiguration.java`, and resolved `./mvnw -B dependency:list`
- Maven Central / Spring / JJWT / Springdoc docs (checked via web search)

> **Security note:** No literal secret values (including the brief's eval webhook secret) appear in this document. Reference placeholder: `<EVAL_WEBHOOK_SECRET>`.

---

## Executive Summary

`old-plan` is well-engineered on the core concurrency invariants (`orders -> dispatch_offers -> riders`, `FOR NO KEY UPDATE`, `SKIP LOCKED`, `clock_timestamp()`, single-tx idempotency/webhook dedup, raw-body HMAC) and aligns closely with the Round 2 brief. Before building from it, address **4 concrete gaps**:

1. **Dual-Jackson risk with `jjwt-jackson:0.12.6`:** Spring Boot `4.1.4` ships Jackson 3 (`tools.jackson.*:3.1.9`) with **no** Jackson 2 `jackson-databind`. Adding `jjwt-jackson` (`0.12.6` or `0.13.0`) drags in Jackson 2 `com.fasterxml.jackson.core:jackson-databind`.
2. **Webhook replay/amount policy needs portal verification:** `old-plan` returns `200 already_processed` on duplicate `event_id` (brief checklist says *"replayed webhooks rejected"*) and marks orders `PAID` even on `amount_mismatch: true`.
3. **Minor factual/copy bugs in `old-plan`:** `START_HERE.md`'s 3-line summary mistakenly says Redis holds the `SKIP LOCKED` queue (it is PostgreSQL); `SYSTEM_DESIGN_V2.md §7` says "4-day deadline" vs the Dec 21–27 window; `old-plan` assumes "zero code written yet" whereas `live/` already has scaffold commits (`3010a96`, `148b726`, `a037f3c`).
4. **Missing dependencies in `live/pom.xml`:** `springdoc-openapi-starter-webmvc-ui:3.3.0` and a JWT library are not added yet; `application.yaml` only defines `spring.application.name: live`.

---

## 1. Round 2 Brief Requirements Checklist

| Requirement | Status in `old-plan` | Notes / Gaps / Drift |
| :--- | :--- | :--- |
| **M1 — Auth & roles** (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN` JWT, validation, consistent error format) | **Covered** | Uniform `{error: {code, message, details}}`, rejects `ADMIN` on `/register`. `AdminSeeder` is nice-to-have (not required by brief). |
| **M2 — Order state machine** (`PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, cancel rules, idempotent create) | **Covered** | Single-tx insert-first idempotency with parsed-record SHA-256 (`422` on mismatch). Enforces `PAID` before `ACCEPTED`. Confirm `POST /api/orders` payload fields on live portal (#4). |
| **M3 — Rider locations** (high-frequency pings, Redis GEO/PostGIS, 60s offline) | **Covered** | Pipelined `GEOADD` + `ZADD riders:last_seen` + `SET NX EX 25` DB throttle + atomic Lua offline sweep + `ZADD GT` startup warm-up. |
| **M4 — Dispatch** (READY -> nearest free rider, 30s timeout, parallel-safe, capacity-safe) | **Covered** | Durable Postgres `SKIP LOCKED` queue + `dispatch:nudge`, `3km -> 7km -> 15km` GEO + Haversine fallback, 60s expired-offer cooldown with fallback if no other rider exists. |
| **M5 — Live tracking** (SSE `GET /api/orders/:id/track`, rider location + status + ETA) | **Covered** | `SseEmitter(0L)`, monotonic `orders.version` snapshot+buffer, Redis Pub/Sub fan-out, `EtaCalculator`, `15s` `: keep-alive`, `X-Accel-Buffering: no`. |
| **M6 — Payments** (HMAC `X-Signature`, idempotent, accept only after `payment.succeeded`) | **Covered (with 2 policy questions)** | Raw-byte HMAC-SHA256, constant-time compare over all `v1=`, `|now - t| <= 300s`. **Verify:** (a) replay expects `200` vs `4xx` (#4), (b) whether `amount_mismatch` should reject instead of marking `PAID` (#2). |
| **M7 — AI support** (`POST /api/support/ask`, tool calls, never invent status, classify delay reasons) | **Covered (minor gap)** | 4 exact read-only tools + `DelayClassifier` + single-shot guarded LLM rephrase with deterministic fallback. Returns `delay_classification` per order; no ops summary endpoint (not strictly required). |
| **G1 — Dispatch race integration tests** | **Covered** | Full Testcontainers IT plan (`DispatchStarvationIT`, `DispatchConcurrencyIT`). |
| **G2 — Simulator script** (brief: 200 orders / 100 riders) | **Covered (upgraded)** | Targets evaluator load (`300 orders / 100 riders in 2 min`) + assertions. |
| **Bonus (+30 pts)** (batching, surge, rate limiting) | **Covered (scoped)** | Rate limiting (Redis Lua) + surge-aware assignment behind flags; 2-order batching sensibly deferred. |
| **Test hooks** (`POST /api/eval/actors`, `GET /api/riders/:id/offers`, `POST /api/payments/webhook`) | **Covered** | Exact paths & JSON keys match brief. Confirm evaluator calls `GET /api/riders/:id/offers` with the rider JWT returned by `/api/eval/actors`. |
| **OpenAPI `/docs` & README SSE docs** | **Covered** | Springdoc UI at `/docs` (`302` redirect to `/swagger-ui/index.html`, verify with `curl -L`). |
| **Walkthrough (§9)** (double assignment, post-timeout accept, location scaling) | **Covered** | Directly answered in `tasks/plan.md`. |
| **Submission (§10–11)** (public repo after Dec 21, 5-day commits, no secrets, live until Jan 31, `README.md`, `ARCHITECTURE.md`, 3-line summary) | **Covered (1 copy bug)** | `START_HERE.md` 3-line summary mistakenly says Redis holds the `SKIP LOCKED` queue — fix to PostgreSQL before submitting. |

---

## 2. Spring Boot 4.1.4 / Java 21 / Stack Compatibility Audit

Exact versions resolved from `live/pom.xml` via `./mvnw -B dependency:list`:

| Component | Resolved in `live/pom.xml` | `old-plan` Assumption | Status / Action |
| :--- | :--- | :--- | :--- |
| **Spring Boot** | `4.1.4` | `4.1.4` | Exact match. |
| **Java** | `21` | `21` (virtual threads) | Exact match. `ReentrantLock` around I/O/`SseEmitter.send()` is still right on Java 21 (pinning fix landed in Java 24). |
| **Hibernate ORM** | `7.4.18.Final` | `7.3+` (native Jackson 3 `JSONB`) | Satisfied on version; still run the `SchemaAndJsonbSmokeIT` round-trip test. |
| **Jackson** | `tools.jackson.core:jackson-core:3.1.9`, `jackson-databind:3.1.9`; `com.fasterxml.jackson.core:jackson-annotations:2.21` | Jackson 3 (`tools.jackson.*`), annotations in `com.fasterxml.jackson.annotation.*` | Exact match. **No** Jackson 2 `jackson-databind` is present by default. |
| **Flyway** | `flyway-core:12.4.0`, `flyway-database-postgresql:12.4.0` | Flyway Postgres | Already in `live/pom.xml`. |
| **Redis / Lettuce** | `spring-data-redis:4.1.4`, `lettuce-core:7.5.2.RELEASE` | Lettuce via `spring-boot-starter-data-redis` | Already in `live/pom.xml`. |
| **Spring Security** | `spring-security-core:7.1.4` | Spring Security 7 | Already in `live/pom.xml`. |
| **PostgreSQL JDBC** | `org.postgresql:postgresql:42.7.15` | PostgreSQL 16 | Already in `live/pom.xml`. |
| **Testcontainers** | `2.0.5` (`testcontainers`, `-junit-jupiter`, `-postgresql`, `-jdbc`, `-database-commons`) | `org.testcontainers.postgresql.PostgreSQLContainer`, `GenericContainer` + `@ServiceConnection(name = "redis")` | Exact match — verified in `live/src/test/java/com/tomato/live/TestcontainersConfiguration.java`. **Change:** pin `postgres:16-alpine` and `redis:7-alpine` instead of `:latest`. |
| **Springdoc OpenAPI** | *Not in `pom.xml`* | `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.0` | Compatible with Spring Boot 4.x; must be added explicitly. |
| **JWT (`jjwt`)** | *Not in `pom.xml`* | `io.jsonwebtoken:jjwt-*:0.12.6` ("verify Jackson 3 coexistence") | **Flag:** `0.13.0` is the latest stable release on Maven Central, and `jjwt-jackson` still targets **Jackson 2** (`com.fasterxml.jackson.core:jackson-databind`). Either switch to `spring-boot-starter-oauth2-resource-server` (Nimbus JOSE+JWT, zero Jackson 2) or explicitly adopt `0.13.0` knowing it pulls Jackson 2 alongside Jackson 3. |

---

## 3. Concurrency, Security & SSE Audit

### Strengths (Verified Sound)
- **Global lock order `orders -> dispatch_offers -> riders`** is consistent across state transitions, dispatch, offer accept, and cancellation.
- **`FOR NO KEY UPDATE` on `orders`/`riders`** avoids PostgreSQL `FOR KEY SHARE` deadlocks when inserting FK rows into `order_events`/`dispatch_offers` (including concurrently with `OfferTimeoutSweeper`).
- **`OfferTimeoutSweeper`** locks only `dispatch_offers` (`FOR UPDATE SKIP LOCKED`) and inserts `order_events` (which acquires `FOR KEY SHARE` on `orders` — compatible with `FOR NO KEY UPDATE`).
- **`clock_timestamp()`** avoids frozen `NOW()` bugs in expiry/cooldown/timeout comparisons.
- **Single-tx insert-first dedup** for both `idempotency_keys` and `webhook_events` guarantees rollbacks never poison keys.
- **Raw-body HMAC-SHA256** checks every `v1=` entry with `MessageDigest.isEqual` (no early break) and catches bad hex as `401`.
- **`chk_rider_capacity CHECK (active_orders_count <= capacity)`** and partial unique index `uq_one_active_offer_per_order` provide strong DB-level defense in depth.

### Subtle Flaws & Edge Cases to Resolve
1. **Webhook replay status code (`M6`):** `old-plan` returns `200 already_processed`; brief evaluation checklist says *"Forged and replayed webhooks rejected."* Confirm exact grader expectation in #4 before locking #2.
2. **Webhook `amount_mismatch` silently marks `PAID`:** `old-plan` accepts `total` or `total * 100`, and if neither matches it still transitions `payment_status = 'PAID'` while logging `amount_mismatch: true`. Decide explicitly in #2 whether mismatch should reject (`400`/`409`) or keep `PENDING` for manual review.
3. **`GET /api/orders/{id}/track?token=<jwt>` query-string JWT:** Acceptable for browser `EventSource`, but query strings leak into reverse-proxy/ALB access logs. Document in `ARCHITECTURE.md` / threat model and redact query strings in access logs.
4. **Redis restart / DB throttle edge case (`M3`):** Because `SET NX EX 25` is strictly shorter than the 60s offline threshold, Postgres `last_ping_at` lags Redis `riders:last_seen` by at most 25s, so the sweeper's `last_ping_at < clock_timestamp() - 60s` guard is safe. Note: `DEL rider:db_sync:<id>` on DB error is essential — keep it.
5. **`acceptOffer` after `is_online` flips `false`:** Intentionally allowing `acceptOffer` right across the 60s offline boundary avoids spurious `409`s. Ensure `rider:active_orders:<id>` is still updated (`afterCommit`) so tracking resumes immediately if the rider pings again.
6. **`START_HERE.md` 3-line summary typo:** Fix *"Redis (GEO, `SKIP LOCKED` queue, ...)"* — the `SKIP LOCKED` queue is **PostgreSQL**.
7. **Unverified `old-plan` claim on `order_events.event_type`:** Documented as allowed values in SQL comments only (no `CHECK` constraint). Acceptable, keeps migrations flexible.
8. **`spring.mvc.async.request-timeout: 86400000`:** Good explicit ceiling on Tomcat; pair with the 15s `: keep-alive` comment so reverse proxies / AWS ALB idle timeouts (60s default) do not drop SSE connections.

---

## 4. Keep / Change / Drop Recommendations (Mapped to Grilling Tickets)

### Ticket #2 — API Contracts, Auth/RBAC & Order State Machine
- **Keep:** Uniform error JSON, ownership (`403`) before state (`409`), `ADMIN` blocked on `/register`, `password_hash = NULL` on `/api/eval/actors`, `orders` + `order_events` schema & `V1__init.sql` invariants, parsed-record SHA-256 idempotency hash, `PAYMENT_AFTER_CANCEL` handling, raw-body constant-time HMAC verification.
- **Change:**
  - Decide JWT stack: prefer `spring-boot-starter-oauth2-resource-server` (Nimbus, no Jackson 2) over `jjwt-jackson:0.12.6`, or explicitly bump to `0.13.0` and document Jackson 2 coexistence.
  - Decide `amount_mismatch` behavior (reject vs flag-and-pay) and webhook replay status code (`200` vs `4xx`, pending #4).
  - Add `springdoc-openapi-starter-webmvc-ui:3.3.0` explicitly to `live/pom.xml`.
- **Drop:** `AdminSeeder` is optional unless needed for manual demo logins; keep `items[]` coordinate alias parsing minimal once #4 confirms the exact portal payload.

### Ticket #3 — Dispatch, Location Store & Offline Sweep
- **Keep:** PostgreSQL `FOR NO KEY UPDATE SKIP LOCKED` as durable dispatch queue + `dispatch:nudge` Pub/Sub wakeup; global lock order `orders -> dispatch_offers -> riders`; `clock_timestamp()`; `uq_one_active_offer_per_order`; `chk_rider_capacity`; `SET NX EX 25` DB throttle with `DEL` on failure; atomic Lua offline sweep; `ZADD GT` warm-up; 30s `rider:active_orders` refresh; Haversine fallback.
- **Change:** Pin `TestcontainersConfiguration.java` images to `postgres:16-alpine` and `redis:7-alpine` (instead of `:latest`).
- **Drop:** Do not re-introduce Redis `LIST`/`BRPOP` queues, `DispatchReconciler`, or separate `dispatch:timeouts` structures (already wisely excluded from `old-plan` v2).

### Ticket #5 — AWS Runtime Architecture & SSE Live Tracking
- **Keep:** `SseEmitter(0L)` + explicit `spring.mvc.async.request-timeout`, `DispatcherType.ASYNC`/`ERROR` permitted, `X-Accel-Buffering: no`, `Cache-Control: no-cache, no-transform`, excluding `text/event-stream` from gzip compression, `EmitterHandle` with `ReentrantLock` + latest-pending slot, monotonic `orders.version` snapshot+buffer, 15s `: keep-alive`, `EtaCalculator`.
- **Change:**
  - Tune `DB_POOL_SIZE` to match the chosen AWS RDS / Postgres instance `max_connections`.
  - Ensure ALB / proxy idle timeout and access-log query-string redaction (for `?token=`) are explicitly configured.
  - Note `old-plan`'s `GET /` `302` redirect to `/docs` works cleanly behind `forward-headers-strategy: framework`.
- **Drop:** Nothing major; `old-plan`'s SSE design is lean for a single-JVM modular monolith (no WebSocket/STOMP bloat).

### Ticket #8 — AI Support Module & Flag-Gated Bonus Extensions
- **Keep:** Exact 4 read-only tools (`getOrderSnapshot`, `getOrderTimeline`, `getLiveTracking`, `classifyDelay`), no `@Transactional` around LLM calls, `NOT hasPendingOffer` check for `NO_RIDER_AVAILABLE`, single-shot guarded LLM rephrase with deterministic fallback, `RATE_LIMIT_ENABLED` defaulting to `false` until G2 passes live.
- **Change:** Consider adding an optional lightweight ops delay-classification summary if helpful for M7 (*"Also classify delay reasons for ops"*), without adding scope risk.
- **Drop:** 2-order batching (keep deferred unless M1–M7 + G1/G2 + rate limit + surge are all green live with buffer).
