-- V4 — per-URL management capability token.
--
-- Stores only the SHA-256 hash (hex, 64 chars) of a high-entropy token that is
-- returned ONCE at create time. Presenting the plaintext later authorizes managing
-- THAT url (soft-delete, view stats) — a per-resource capability, not a user
-- account. Nullable on purpose: rows created before this migration have no token
-- and are therefore not manageable via those endpoints (acceptable for a fresh
-- demo DB; documented in the README/architecture).
ALTER TABLE url ADD COLUMN management_token_hash VARCHAR(64);
