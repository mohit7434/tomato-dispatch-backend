-- Delay reasons for ops (M7). One open report per (order, reason); closed when the delay ends.
-- Customer question text is never stored.
CREATE TABLE delay_reports (
    id                BIGSERIAL PRIMARY KEY,
    order_id          UUID        NOT NULL REFERENCES orders (id),
    reason            TEXT        NOT NULL CHECK (reason IN (
                          'PAYMENT_PENDING', 'RESTAURANT_SLOW_TO_ACCEPT', 'PREP_OVERRUN', 'NO_RIDER',
                          'RIDER_SLOW_TO_PICKUP', 'RIDER_OFFLINE', 'IN_TRANSIT_DELAY')),
    stage_minutes     INTEGER     NOT NULL CHECK (stage_minutes >= 0),
    detail            TEXT        NOT NULL,
    first_detected_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at       TIMESTAMPTZ
);

-- At most one open report per order and reason.
CREATE UNIQUE INDEX uq_delay_reports_open ON delay_reports (order_id, reason) WHERE resolved_at IS NULL;

-- Ops view of open delays, oldest first.
CREATE INDEX idx_delay_reports_open ON delay_reports (first_detected_at) WHERE resolved_at IS NULL;
