package com.mayank.shortener.repository;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Change-safety guard: proves {@code hbm2ddl.auto=validate} fails fast when the
 * live schema diverges from {@link UrlEntity}. Here the {@code url} table is
 * created without {@code click_count}; validation must reject it rather than let
 * the application start against a mismatched schema.
 */
@Testcontainers
class SchemaValidationMismatchTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Test
    void validateRejectsSchemaMissingAColumn() throws Exception {
        createDivergentSchema();

        Map<String, Object> settings = new HashMap<>();
        settings.put("hibernate.connection.url", postgres.getJdbcUrl());
        settings.put("hibernate.connection.username", postgres.getUsername());
        settings.put("hibernate.connection.password", postgres.getPassword());
        settings.put("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect");
        settings.put("hibernate.hbm2ddl.auto", "validate");

        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySettings(settings)
                .build();
        try {
            Metadata metadata = new MetadataSources(registry)
                    .addAnnotatedClass(UrlEntity.class)
                    .buildMetadata();

            // Building the SessionFactory triggers schema validation.
            assertThatThrownBy(metadata::buildSessionFactory)
                    .isInstanceOf(SchemaManagementException.class)
                    .hasMessageContaining("click_count");
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }

    /** Creates a {@code url} table that deliberately omits {@code click_count}. */
    private void createDivergentSchema() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SEQUENCE url_seq START WITH 1 INCREMENT BY 50");
            // Mirror the real schema but deliberately omit click_count, so validation fails on
            // exactly that column (deterministic regardless of how many columns the entity maps).
            statement.execute("""
                    CREATE TABLE url (
                        id                    BIGINT        NOT NULL,
                        original_url          VARCHAR(2048) NOT NULL,
                        short_code            VARCHAR(16)   NOT NULL,
                        url_hash              VARCHAR(64)   NOT NULL,
                        custom_alias          BOOLEAN       NOT NULL,
                        created_at            TIMESTAMPTZ   NOT NULL,
                        expires_at            TIMESTAMPTZ,
                        active                BOOLEAN       NOT NULL,
                        management_token_hash VARCHAR(64),
                        CONSTRAINT pk_url PRIMARY KEY (id)
                    )
                    """);
        }
    }
}
