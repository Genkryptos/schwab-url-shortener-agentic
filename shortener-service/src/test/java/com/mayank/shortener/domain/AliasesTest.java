package com.mayank.shortener.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure unit tests for custom-alias validation. */
class AliasesTest {

    @ParameterizedTest
    @ValueSource(strings = {"promo123", "my-link-2026", "ABCD_efgh", "12345678", "sixteenchars__16"})
    void acceptsValidAliases(String alias) {
        assertThatCode(() -> Aliases.validate(alias)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "short7x",                 // 7 chars — would overlap generated namespace
            "seventeenchars_17",       // 17 chars — too long
            "has space",               // illegal char
            "bad!chars",               // illegal char
            "with/slash",              // illegal char
    })
    void rejectsInvalidAliases(String alias) {
        assertThatThrownBy(() -> Aliases.validate(alias)).isInstanceOf(InvalidAliasException.class);
    }

    @Test
    void rejectsNull() {
        assertThatThrownBy(() -> Aliases.validate(null)).isInstanceOf(InvalidAliasException.class);
    }

    @Test
    void minAliasLengthExceedsMaxGeneratedLength() {
        // The invariant that keeps the two namespaces disjoint by length.
        org.assertj.core.api.Assertions.assertThat(Aliases.MIN_ALIAS_LENGTH)
                .isGreaterThan(Aliases.MAX_GENERATED_CODE_LENGTH);
    }
}
