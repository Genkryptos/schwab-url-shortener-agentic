package com.mayank.shortener.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure unit tests for URL validation + normalization. */
class UrlValidatorTest {

    private final UrlValidator validator = new UrlValidator(new SsrfGuard());

    @ParameterizedTest
    @CsvSource({
            // input, expected normalized
            "http://example.com,                  http://example.com/",
            "https://Example.COM,                 https://example.com/",
            "http://example.com:80/path,          http://example.com/path",
            "https://example.com:443/a,           https://example.com/a",
            "http://example.com:8080/a,           http://example.com:8080/a",
            "https://example.com/p?b=2&a=1#frag,  https://example.com/p?b=2&a=1",
            "  https://example.com/x  ,           https://example.com/x",
            "http://user:pass@example.com/x,      http://example.com/x",
    })
    void normalizes(String input, String expected) {
        assertThat(validator.validate(input).normalized()).isEqualTo(expected);
    }

    @Test
    void preservesQueryOrderAndCase() {
        assertThat(validator.validate("https://example.com/P?Z=1&a=2").normalized())
                .isEqualTo("https://example.com/P?Z=1&a=2");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ftp://example.com",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "example.com",          // no scheme
            "http://",              // no host
    })
    void rejectsNonHttpOrMalformed(String input) {
        assertThatThrownBy(() -> validator.validate(input)).isInstanceOf(InvalidUrlException.class);
    }

    @Test
    void rejectsBlankAndOverlong() {
        assertThatThrownBy(() -> validator.validate("   ")).isInstanceOf(InvalidUrlException.class);
        assertThatThrownBy(() -> validator.validate("https://example.com/" + "a".repeat(2100)))
                .isInstanceOf(InvalidUrlException.class);
    }

    @Test
    void rejectsSsrfHostsAsUnsafe() {
        assertThatThrownBy(() -> validator.validate("http://169.254.169.254/latest/meta-data"))
                .isInstanceOf(UnsafeUrlException.class);
        assertThatThrownBy(() -> validator.validate("http://localhost:9000/admin"))
                .isInstanceOf(UnsafeUrlException.class);
    }
}
