-- V2 — support idempotent canonical creates and custom aliases.
--
-- custom_alias  : true when short_code is a caller-supplied alias (vs generated).
-- url_hash      : SHA-256 hex of the normalized URL — the idempotency key. A
--                 fixed-width digest is indexed instead of original_url so the
--                 unique index can never hit btree's row-size limit on long URLs.
--
-- Canonical row = generated code, no expiry. The partial unique index enforces
-- "at most one canonical row per normalized URL", which is what makes create
-- idempotent and duplicate-free even under concurrent identical requests: the
-- loser of a race gets a constraint violation and re-reads the winner's row.

ALTER TABLE url ADD COLUMN custom_alias BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE url ADD COLUMN url_hash VARCHAR(64);
-- Backfill any pre-existing rows (none on a fresh DB) before enforcing NOT NULL.
UPDATE url SET url_hash = encode(sha256(original_url::bytea), 'hex') WHERE url_hash IS NULL;
ALTER TABLE url ALTER COLUMN url_hash SET NOT NULL;

CREATE UNIQUE INDEX ux_url_canonical
    ON url (url_hash)
    WHERE NOT custom_alias AND expires_at IS NULL;

-- The id is now allocated by the application (SELECT nextval) before insert, so
-- the short code (Base62 of the id) can be set on the row up front. With no
-- Hibernate pooled optimizer in play, step the sequence by 1 for dense ids /
-- compact codes (the V1 increment of 50 matched the old allocationSize).
ALTER SEQUENCE url_seq INCREMENT BY 1;
