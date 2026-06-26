-- V1__init.sql — single source of schema truth for the Url aggregate.
-- The JPA entity (com.mayank.shortener.repository.UrlEntity) is validated
-- against this schema at startup (spring.jpa.hibernate.ddl-auto=validate);
-- any divergence fails fast. Change the schema here, never via Hibernate DDL.

-- Sequence backing url.id. Increment matches the entity's @SequenceGenerator
-- allocationSize (50) so Hibernate's pooled optimizer reserves blocks safely.
CREATE SEQUENCE url_seq START WITH 1 INCREMENT BY 50;

CREATE TABLE url (
    id           BIGINT        NOT NULL,
    original_url VARCHAR(2048) NOT NULL,
    short_code   VARCHAR(16)   NOT NULL,
    created_at   TIMESTAMPTZ   NOT NULL,
    expires_at   TIMESTAMPTZ,
    active       BOOLEAN       NOT NULL DEFAULT TRUE,
    click_count  BIGINT        NOT NULL DEFAULT 0,
    CONSTRAINT pk_url PRIMARY KEY (id)
);

-- Uniqueness of the short code (enforced at the DB, not just the app).
CREATE UNIQUE INDEX ux_url_short_code ON url (short_code);

-- Supports active lookups, e.g. findActiveByShortCode: resolves a short code
-- among active rows only. Partial index keeps it small and selective.
CREATE INDEX ix_url_short_code_active ON url (short_code) WHERE active;
