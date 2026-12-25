-- M3 / M4 / M5 schema. Postgres is the source of truth; these rules hold even if code misses a case.

-- A rider holds at most one open offer at a time.
CREATE UNIQUE INDEX uq_offers_one_pending_per_rider
    ON offers (rider_id) WHERE status = 'PENDING';

-- A rider is never offered the same order twice (any status).
ALTER TABLE offers ADD CONSTRAINT uq_offers_order_rider UNIQUE (order_id, rider_id);

-- Rider offer lookups (GET /api/riders/{id}/offers, sweepers).
CREATE INDEX idx_offers_rider_status ON offers (rider_id, status);

-- Expiry scans by the reconciler.
CREATE INDEX idx_offers_pending_expiry ON offers (expires_at) WHERE status = 'PENDING';

-- Reconciler: READY orders still waiting for a rider.
CREATE INDEX idx_orders_ready_unassigned
    ON orders (created_at) WHERE status = 'READY' AND rider_id IS NULL;

-- Rider's assigned orders.
CREATE INDEX idx_orders_rider ON orders (rider_id) WHERE rider_id IS NOT NULL;

-- Preparation time for the ETA.
ALTER TABLE restaurants
    ADD COLUMN prep_minutes INTEGER NOT NULL DEFAULT 15 CHECK (prep_minutes >= 0);
