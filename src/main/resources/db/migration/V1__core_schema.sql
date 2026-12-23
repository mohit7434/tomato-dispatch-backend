-- Core tables for Tomato. Postgres is the source of truth; race safety lives here.

CREATE TABLE users (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email         TEXT        NOT NULL UNIQUE,
    password_hash TEXT        NOT NULL,
    role          TEXT        NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
    id         UUID PRIMARY KEY REFERENCES users (id),
    name       TEXT        NOT NULL,
    is_open    BOOLEAN     NOT NULL DEFAULT false,
    lat        DOUBLE PRECISION NOT NULL,
    lng        DOUBLE PRECISION NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE customers (
    id           UUID PRIMARY KEY REFERENCES users (id),
    address_text TEXT,
    lat          DOUBLE PRECISION NOT NULL,
    lng          DOUBLE PRECISION NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE riders (
    id         UUID PRIMARY KEY REFERENCES users (id),
    status     TEXT    NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('AVAILABLE', 'OFFLINE')),
    capacity   INTEGER NOT NULL CHECK (capacity > 0),
    active     INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (active >= 0 AND active <= capacity)
);

CREATE TABLE orders (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id    UUID        NOT NULL REFERENCES customers (id),
    restaurant_id  UUID        NOT NULL REFERENCES restaurants (id),
    rider_id       UUID        REFERENCES riders (id),
    status         TEXT        NOT NULL DEFAULT 'PLACED'
                   CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status TEXT        NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING', 'PAID')),
    total_cents    BIGINT      NOT NULL CHECK (total_cents >= 0),
    drop_lat       DOUBLE PRECISION NOT NULL,
    drop_lng       DOUBLE PRECISION NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Audit row for every status change (written in the same transaction as the change).
CREATE TABLE order_audit (
    id          BIGSERIAL PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    from_status TEXT,
    to_status   TEXT        NOT NULL,
    changed_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Idempotent order creation: one stored key per customer, plus hash of the raw body.
CREATE TABLE idempotency_keys (
    customer_id UUID        NOT NULL REFERENCES customers (id),
    idem_key    TEXT        NOT NULL,
    body_sha256 CHAR(64)    NOT NULL,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (customer_id, idem_key)
);

CREATE TABLE offers (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id   UUID        NOT NULL REFERENCES orders (id),
    rider_id   UUID        NOT NULL REFERENCES riders (id),
    status     TEXT        NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED')),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Never two live offers for one order.
CREATE UNIQUE INDEX uq_offers_one_pending_per_order
    ON offers (order_id) WHERE status = 'PENDING';

-- Never two riders win the same order.
CREATE UNIQUE INDEX uq_offers_one_accepted_per_order
    ON offers (order_id) WHERE status = 'ACCEPTED';

-- Payment webhooks: the event id is the unique key, so duplicates insert nothing.
CREATE TABLE payment_events (
    event_id    TEXT        PRIMARY KEY,
    order_id    UUID        NOT NULL REFERENCES orders (id),
    amount_cents BIGINT     NOT NULL CHECK (amount_cents >= 0),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
