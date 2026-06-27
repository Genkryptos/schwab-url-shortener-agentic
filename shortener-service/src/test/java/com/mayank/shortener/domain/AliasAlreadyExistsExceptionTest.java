package com.mayank.shortener.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * The alias-conflict path: a custom alias bypasses generation, so a clash is not
 * prevented by construction but surfaces as this typed domain exception. These
 * tests pin the contract callers rely on; the JDBC/JPA → exception translation
 * itself is wired and verified in the service/persistence layer.
 */
class AliasAlreadyExistsExceptionTest {

    @Test
    void carriesTheRejectedAliasAndIsUnchecked() {
        AliasAlreadyExistsException ex = new AliasAlreadyExistsException("my-link");

        assertThat(ex).isInstanceOf(RuntimeException.class);
        assertThat(ex.alias()).isEqualTo("my-link");
        assertThat(ex.getMessage()).contains("my-link");
    }

    @Test
    void preservesTheUnderlyingCause() {
        var cause = new IllegalStateException("duplicate key value violates unique constraint");
        AliasAlreadyExistsException ex = new AliasAlreadyExistsException("promo2026", cause);

        assertThat(ex.alias()).isEqualTo("promo2026");
        assertThat(ex.getCause()).isSameAs(cause);
    }
}
