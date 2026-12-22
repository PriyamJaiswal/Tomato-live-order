# Tomato Live — API & Realtime Specification

All endpoints return JSON (except SSE `GET /api/orders/:id/track`). OpenAPI UI is served at **`/docs`** (`GET /` redirects `302` to `/docs`).

## 1. Authentication & Error Envelope (M1)

- **Header:** `Authorization: Bearer <jwt>` (signed HS256 via Nimbus JOSE/JWT).
- **SSE fallback:** `GET /api/orders/:id/track?token=<jwt>` also accepted for browser `EventSource`.
- **Roles:** `CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`. Public `POST /api/auth/register` rejects `ADMIN`.
- **Authorization order:** Ownership check (`403 Forbidden`) always executes **before** state check (`409 Conflict`).
- **Uniform Error JSON:**
```json
{
  "error": {
    "code": "ILLEGAL_TRANSITION",
    "message": "Cannot transition order from PICKED_UP to CANCELLED",
    "details": {}
  }
}
```

---

## 2. Core Required Endpoints

### `POST /api/orders` (Role: `CUSTOMER`)
- **Required header:** `Idempotency-Key: <string>` (missing → `400`).
- **Idempotency rule:** `(customer_id, endpoint, idempotency_key)` stores SHA-256 of the canonical parsed request. Same key + same hash replays original response; same key + different hash returns **`422 IDEMPOTENCY_KEY_REUSED`**.
- **Request:**
```json
{
  "restaurant_id": "uuid",
  "items": [{"name": "Margherita", "qty": 1, "price": 299.00}],
  "delivery_location": {"lat": 12.9716, "lng": 77.5946}
}
```
*(Accept flat `drop_lat`/`drop_lng` aliases if supplied. Verified against official assignment page: no stricter item schema is mandated.)*
- **Response (`201 Created`):** Must include `id`, `status` (`"PLACED"`), `payment_status` (`"PENDING"`), `total`, `version`.

### `GET /api/orders/:id` (Role: owning `CUSTOMER` / `RESTAURANT` / assigned `RIDER` / `ADMIN`)
- **Response (`200 OK`):** Order snapshot including `id`, `status`, `payment_status`, `total`, `assigned_rider_id`, `version`, `eta_seconds` (when active).

### `POST /api/orders/:id/status` (Role-gated per transition)
- **Request:** `{"status": "ACCEPTED" | "READY" | "PICKED_UP" | "DELIVERED" | "CANCELLED", "reason": "..."}`
- **Legal transitions:**
  | From | To | Allowed Role | Precondition |
  | :--- | :--- | :--- | :--- |
  | `PLACED` | `ACCEPTED` | `RESTAURANT` (owner), `ADMIN` | `payment_status == 'PAID'` |
  | `ACCEPTED` | `READY` | `RESTAURANT` (owner), `ADMIN` | Enqueues dispatch + `dispatch:nudge` |
  | `READY` | `PICKED_UP` | assigned `RIDER`, `ADMIN` | Rider assigned to order |
  | `PICKED_UP` | `DELIVERED` | assigned `RIDER`, `ADMIN` | Decrements `active_order_count` |
  | `PLACED`, `ACCEPTED` | `CANCELLED` | `CUSTOMER` (owner), `RESTAURANT` (owner), `ADMIN` | — |
  | `READY` | `CANCELLED` | `CUSTOMER` (owner), `RESTAURANT` (owner), `ADMIN` | Cancels active offer; releases rider capacity if assigned |
  | `PICKED_UP`, `DELIVERED` | `CANCELLED` | — | Always `409 ILLEGAL_TRANSITION` |

### `POST /api/riders/:id/location` (Role: owning `RIDER`, `ADMIN`)
- **Request:** `{"lat": 12.9720, "lng": 77.5950}`
- **Behavior:** Pipelined Redis `GEOADD` + `ZADD riders:last_seen`, throttled Postgres write (`SET NX EX 25`), publishes live tracking + ETA for active orders.

### `GET /api/riders/:id/offers` (Role: owning `RIDER`, `ADMIN`)
- **Response (`200 OK`):**
```json
{
  "offers": [
    {"offer_id": "uuid", "order_id": "uuid"}
  ]
}
```

### `POST /api/riders/:id/offers/:offerId/accept` (Role: owning `RIDER`, `ADMIN`)
- **Behavior:** Locks `orders -> dispatch_offers -> riders`. Requires `status = 'PENDING' AND expires_at > clock_timestamp()` and `active_order_count < capacity`.
- **Expired/late accept:** Returns **`409 OFFER_EXPIRED`**.
- **Already claimed:** Returns **`409 OFFER_ALREADY_CLAIMED`** / **`409 ORDER_ALREADY_ASSIGNED`**.
- **Over capacity:** Returns **`409 RIDER_AT_CAPACITY`**.

### `GET /api/orders/:id/track` (SSE — Role: owning `CUSTOMER` / `RESTAURANT` / assigned `RIDER` / `ADMIN`)
- **Content-Type:** `text/event-stream` (`X-Accel-Buffering: no`, `Cache-Control: no-cache, no-transform`).
- **Keep-alive:** `: keep-alive\n\n` every 15 seconds.
- **Events:**
  - `snapshot` — sent immediately after subscribe (includes `order_id`, `status`, `version`, `assigned_rider_id`, `lat`, `lng`, `eta_seconds`)
  - `status` — emitted on status/assignment change (`version` strictly increasing)
  - `location` — emitted on rider ping (`lat`, `lng`, `eta_seconds`, `updated_at`)

```text
event: snapshot
data: {"order_id":"...","status":"PICKED_UP","version":4,"lat":12.972,"lng":77.595,"eta_seconds":420}

: keep-alive

event: location
data: {"order_id":"...","lat":12.973,"lng":77.596,"eta_seconds":380,"updated_at":"2026-12-23T10:00:05Z"}
```

---

## 3. Eval Hook (Flag-Gated: `ENABLE_EVAL_HOOKS=true`)

### `POST /api/eval/actors`
- **Request:**
```json
{"riders": 5, "restaurants": 2, "customers": 3, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2}
```
- **Response (`200 OK`):**
```json
{
  "riders": [{"id": "uuid", "token": "jwt", "capacity": 2}],
  "restaurants": [{"id": "uuid", "token": "jwt"}],
  "customers": [{"id": "uuid", "token": "jwt"}]
}
```

---

## 4. Payment Webhook (M6)

### `POST /api/payments/webhook`
- **Required header:** `X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw_body>")>`
- **Secret env var:** `PAYMENT_WEBHOOK_SECRET` (set on AWS host only — never committed).
- **Request:**
```json
{"id": "evt_123", "type": "payment.succeeded", "data": {"order_id": "uuid", "amount": 299.00}}
```
- **Responses:**
  - Invalid/missing signature or `|now - t| > 300s` → **`401 INVALID_SIGNATURE`**
  - Duplicate `id` (`event_id`) → **`200 OK` (`{"status": "already_processed"}`)**
  - `data.amount != orders.total` → **`400 AMOUNT_MISMATCH`** (recorded in `payment_events`, order stays `PENDING`)
  - Valid payment on `CANCELLED` order → **`200 OK` (`{"status": "payment_after_cancel"}`)** (audit event recorded, order stays `CANCELLED`)
  - Valid payment → **`200 OK` (`{"status": "processed"}`)**, sets `payment_status = 'PAID'`

---

## 5. AI Support & Ops Delay Classification (M7)

### `POST /api/support/ask` (Role: `CUSTOMER` own orders, `ADMIN` any order)
- **Request:** `{"order_id": "uuid", "question": "Why is my order late?"}`
- **Exact internal read-only tools:** `getOrderSnapshot`, `getOrderTimeline`, `getLiveTracking`, `classifyDelay`.
- **Response (`200 OK`):**
```json
{
  "order_id": "uuid",
  "status": "READY",
  "delay_classification": "NO_RIDER_AVAILABLE",
  "answer": "Your order is READY and waiting for a nearby rider to accept.",
  "tools_called": ["getOrderSnapshot", "getOrderTimeline", "getLiveTracking", "classifyDelay"],
  "grounded": true,
  "mode": "deterministic"
}
```

### `GET /api/ops/delays` (Role: `ADMIN`, optional ops summary)
- Returns counts and sample order IDs grouped by `DelayReason`.
