-- Menu with server-side prices. Orders snapshot names and prices at order time.
CREATE TABLE menu_items (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    restaurant_id UUID    NOT NULL REFERENCES restaurants (id),
    name          TEXT    NOT NULL,
    price_cents   BIGINT  NOT NULL CHECK (price_cents >= 0),
    available     BOOLEAN NOT NULL DEFAULT true
);

-- Snapshot of what was ordered. menu_item_id is a reference only, with no FK,
-- so later menu edits never change past orders.
CREATE TABLE order_items (
    id               BIGSERIAL PRIMARY KEY,
    order_id         UUID    NOT NULL REFERENCES orders (id),
    menu_item_id     UUID    NOT NULL,
    item_name        TEXT    NOT NULL,
    unit_price_cents BIGINT  NOT NULL CHECK (unit_price_cents >= 0),
    quantity         INTEGER NOT NULL CHECK (quantity > 0)
);

CREATE INDEX idx_order_items_order ON order_items (order_id);

-- Audit rows say who did what. actor_id is nullable for system events.
ALTER TABLE order_audit
    ADD COLUMN action     TEXT NOT NULL,
    ADD COLUMN actor_id   UUID,
    ADD COLUMN actor_role TEXT CHECK (actor_role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN', 'SYSTEM')),
    ADD COLUMN reason     TEXT;
