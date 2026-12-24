-- Order-level payment summary gains refund states.
-- V1 created this CHECK inline, so Postgres named it orders_payment_status_check.
ALTER TABLE orders DROP CONSTRAINT orders_payment_status_check;
ALTER TABLE orders ADD CONSTRAINT orders_payment_status_check
    CHECK (payment_status IN ('PENDING', 'PAID', 'REFUND_PENDING', 'REFUNDED', 'REFUND_FAILED'));

-- One row per payment attempt. An order can have many attempts.
CREATE TABLE payments (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id       UUID        NOT NULL REFERENCES orders (id),
    amount_cents   BIGINT      NOT NULL CHECK (amount_cents >= 0),
    currency       TEXT        NOT NULL DEFAULT 'INR' CHECK (currency = 'INR'),
    -- NULL when the payment arrived by webhook without an initiate call.
    payment_method TEXT        CHECK (payment_method IN ('UPI', 'CARD')),
    status         TEXT        NOT NULL
                   CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED', 'REFUND_PENDING', 'REFUNDED', 'REFUND_FAILED')),
    transaction_id TEXT        UNIQUE,
    note           TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_payments_order ON payments (order_id);

-- At most one open attempt per order, so a double click reuses it.
CREATE UNIQUE INDEX uq_payments_one_pending_per_order
    ON payments (order_id) WHERE status = 'PENDING';

-- At most one successful payment per order.
CREATE UNIQUE INDEX uq_payments_one_success_per_order
    ON payments (order_id) WHERE status = 'SUCCESS';

-- Webhook events record their type and the payment they settled.
ALTER TABLE payment_events
    ADD COLUMN type       TEXT NOT NULL DEFAULT 'payment.succeeded',
    ADD COLUMN payment_id UUID REFERENCES payments (id);
ALTER TABLE payment_events ALTER COLUMN type DROP DEFAULT;
