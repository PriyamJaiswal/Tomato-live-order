# Glossary

Canonical domain vocabulary for **Tomato Live** (single bounded context). Use these exact terms across API contracts, SQL schema, Java code, tests, and architecture docs.

| Term | Definition |
| :--- | :--- |
| **Actor** | An authenticated principal interacting with the platform, assigned exactly one role: `CUSTOMER`, `RESTAURANT`, `RIDER`, or `ADMIN`. |
| **Order** | A customer's food delivery request from one restaurant to a delivery coordinate, carrying monetary `total`, line items, payment state, fulfillment status, and a monotonic `version`. |
| **OrderStatus** | The legal lifecycle state of an Order: `PLACED`, `ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, or `CANCELLED`. |
| **PaymentStatus** | The settlement state of an Order: `PENDING`, `PAID`, or `FAILED`. An Order may only transition from `PLACED` to `ACCEPTED` when `PaymentStatus` is `PAID`. |
| **DispatchOffer** | A time-bounded (30s) exclusive invitation sent to one online Rider to fulfill a `READY` Order. States: `PENDING`, `ACCEPTED`, `EXPIRED`, `CANCELLED`. At most one `PENDING` or `ACCEPTED` offer may exist per Order. |
| **OfferCooldown** | A 60-second temporary exclusion window after a Rider's DispatchOffer expires, preventing immediate re-offering to the same Rider while other eligible Riders are nearby. |
| **RiderCapacity** | The maximum number of concurrent active Orders (`READY` or `PICKED_UP`) a Rider may hold. Active count must never exceed capacity (`active_order_count <= capacity`). |
| **LocationPing** | A periodic coordinate report (expected every 5 seconds) sent by a Rider to maintain online presence, power nearest-rider dispatch queries, and stream live ETA updates. |
| **IdempotencyRecord** | A stored `(actor_id, endpoint, idempotency_key)` entry with a SHA-256 hash of the canonical request used to replay identical retries safely and reject payload mismatches. |
| **PaymentEvent** | A verified incoming payment webhook record keyed by provider `event_id` to guarantee idempotent processing and maintain an audit trail of accepted and rejected events. |
| **DelayReason** | A deterministic operational classification explaining why an Order is late: `NONE`, `PAYMENT_PENDING`, `RESTAURANT_PREP_DELAY`, `NO_RIDER_AVAILABLE`, `RIDER_OFFLINE`, `PICKUP_DELAY`, or `TRANSIT_DELAY`. |
