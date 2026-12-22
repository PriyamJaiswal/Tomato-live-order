-- Tomato Live V1 Schema (Flyway)
-- Copy to src/main/resources/db/migration/V1__init.sql during implementation.
-- Immutable after first deployment; use V2__*.sql for subsequent changes.

CREATE TABLE users (
    id              UUID PRIMARY KEY,
    role            VARCHAR(20) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    name            TEXT NOT NULL,
    email           TEXT,
    password_hash   TEXT,                        -- NULL allowed for /api/eval/actors
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX uq_users_email_lower ON users(LOWER(email)) WHERE email IS NOT NULL;

CREATE TABLE restaurants (
    id              UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    lat             DOUBLE PRECISION NOT NULL CHECK (lat BETWEEN -85.05112878 AND 85.05112878),
    lng             DOUBLE PRECISION NOT NULL CHECK (lng BETWEEN -180 AND 180),
    is_open         BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE riders (
    id                  UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    capacity            INT NOT NULL DEFAULT 2 CHECK (capacity BETWEEN 1 AND 20),
    active_order_count  INT NOT NULL DEFAULT 0 CHECK (active_order_count >= 0),
    is_online           BOOLEAN NOT NULL DEFAULT FALSE,
    last_lat            DOUBLE PRECISION CHECK (last_lat IS NULL OR last_lat BETWEEN -85.05112878 AND 85.05112878),
    last_lng            DOUBLE PRECISION CHECK (last_lng IS NULL OR last_lng BETWEEN -180 AND 180),
    last_ping_at        TIMESTAMPTZ,
    CONSTRAINT chk_rider_capacity CHECK (active_order_count <= capacity)
);

CREATE TABLE orders (
    id                  UUID PRIMARY KEY,
    customer_id         UUID NOT NULL REFERENCES users(id),
    restaurant_id       UUID NOT NULL REFERENCES restaurants(id),
    assigned_rider_id   UUID REFERENCES riders(id),
    status              VARCHAR(20) NOT NULL CHECK (status IN (
                            'PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'
                        )),
    payment_status      VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID', 'FAILED')),
    total               NUMERIC(10, 2) NOT NULL CHECK (total >= 0 AND total <= 99999999.99),
    items               JSONB NOT NULL DEFAULT '[]'::jsonb,
    pickup_lat          DOUBLE PRECISION NOT NULL CHECK (pickup_lat BETWEEN -85.05112878 AND 85.05112878),
    pickup_lng          DOUBLE PRECISION NOT NULL CHECK (pickup_lng BETWEEN -180 AND 180),
    drop_lat            DOUBLE PRECISION NOT NULL CHECK (drop_lat BETWEEN -85.05112878 AND 85.05112878),
    drop_lng            DOUBLE PRECISION NOT NULL CHECK (drop_lng BETWEEN -180 AND 180),
    version             BIGINT NOT NULL DEFAULT 0,   -- Monotonic counter for SSE snapshot ordering
    dispatch_attempts   INT NOT NULL DEFAULT 0,
    next_dispatch_at    TIMESTAMPTZ,
    needs_ops_attention BOOLEAN NOT NULL DEFAULT FALSE,
    placed_at           TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    accepted_at         TIMESTAMPTZ,
    ready_at            TIMESTAMPTZ,
    picked_up_at        TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    cancelled_at        TIMESTAMPTZ,
    cancel_reason       TEXT,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX idx_orders_customer ON orders(customer_id, placed_at DESC);
CREATE INDEX idx_orders_restaurant ON orders(restaurant_id, placed_at DESC);
CREATE INDEX idx_orders_rider_active ON orders(assigned_rider_id)
    WHERE status IN ('READY', 'PICKED_UP');
CREATE INDEX idx_orders_dispatch_queue ON orders(next_dispatch_at, ready_at)
    WHERE status = 'READY' AND assigned_rider_id IS NULL;

CREATE OR REPLACE FUNCTION set_orders_updated_at() RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = clock_timestamp();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_orders_updated_at
    BEFORE UPDATE ON orders
    FOR EACH ROW EXECUTE FUNCTION set_orders_updated_at();

CREATE TABLE order_events (
    id              BIGSERIAL PRIMARY KEY,
    order_id        UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    event_type      VARCHAR(40) NOT NULL DEFAULT 'STATUS_CHANGED',
    -- ORDER_CREATED | STATUS_CHANGED | PAYMENT_SUCCEEDED | PAYMENT_FAILED |
    -- PAYMENT_AFTER_CANCEL | OFFER_CREATED | OFFER_ACCEPTED | OFFER_EXPIRED | OFFER_CANCELLED
    from_status     VARCHAR(20),
    to_status       VARCHAR(20) NOT NULL,
    actor_id        UUID,
    actor_role      VARCHAR(20),
    metadata        JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX idx_order_events_order ON order_events(order_id, created_at);

CREATE TABLE dispatch_offers (
    id              UUID PRIMARY KEY,
    order_id        UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id        UUID NOT NULL REFERENCES riders(id),
    status          VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'CANCELLED')),
    attempt_no      INT NOT NULL DEFAULT 1,
    expires_at      TIMESTAMPTZ NOT NULL,
    responded_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX uq_one_active_offer_per_order
    ON dispatch_offers(order_id) WHERE status IN ('PENDING', 'ACCEPTED');
CREATE INDEX idx_offers_order_rider_recent ON dispatch_offers(order_id, rider_id, created_at DESC);
CREATE INDEX idx_offers_rider_pending ON dispatch_offers(rider_id) WHERE status = 'PENDING';
CREATE INDEX idx_offers_expiry ON dispatch_offers(expires_at) WHERE status = 'PENDING';

CREATE TABLE idempotency_keys (
    idempotency_key TEXT NOT NULL,
    actor_id        UUID NOT NULL,
    endpoint        TEXT NOT NULL,
    request_hash    TEXT NOT NULL,
    status_code     INT NOT NULL,
    response_body   JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (actor_id, endpoint, idempotency_key)
);

CREATE TABLE payment_events (
    event_id        TEXT PRIMARY KEY,
    event_type      TEXT NOT NULL,
    order_id        UUID,
    outcome         VARCHAR(40) NOT NULL CHECK (outcome IN (
                        'PROCESSED', 'PAYMENT_AFTER_CANCEL', 'REJECTED_AMOUNT_MISMATCH', 'IGNORED'
                    )),
    payload         JSONB NOT NULL,
    processed_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
