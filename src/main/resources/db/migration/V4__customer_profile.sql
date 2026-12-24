-- Customer profile fields for self-registration.
-- Nullable in the database so existing rows (for example eval-seeded customers) stay valid;
-- the register API requires both.
ALTER TABLE customers
    ADD COLUMN name  TEXT,
    ADD COLUMN phone TEXT;

-- Emails are stored lowercase, so lookups and the unique constraint are case-insensitive in practice.
UPDATE users SET email = lower(email) WHERE email <> lower(email);
