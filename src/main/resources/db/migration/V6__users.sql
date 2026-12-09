-- =====================================================================
-- Hardening: users and account ownership
--
--  users                 login identities; only a BCrypt hash of the password is stored
--  accounts.owner_user_id  who may spend from (and read) the account; NULL for system
--                        accounts (cash, fees, in-flight), which only admins touch
--
-- Ownership is set once and never changes: authorization is checked before the
-- transfer's transaction starts, so it must not be able to change underneath it.
-- =====================================================================

CREATE TABLE users (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    username       TEXT        NOT NULL UNIQUE CHECK (username ~ '^[a-z0-9_.-]{3,50}$'),
    password_hash  TEXT        NOT NULL,
    role           TEXT        NOT NULL CHECK (role IN ('USER', 'ADMIN')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE accounts ADD COLUMN owner_user_id BIGINT REFERENCES users (id);
CREATE INDEX idx_accounts_owner ON accounts (owner_user_id);

CREATE FUNCTION reject_owner_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.owner_user_id IS DISTINCT FROM OLD.owner_user_id THEN
        RAISE EXCEPTION 'account % owner cannot change', OLD.id USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER accounts_owner_immutable
    BEFORE UPDATE OF owner_user_id ON accounts
    FOR EACH ROW EXECUTE FUNCTION reject_owner_change();
