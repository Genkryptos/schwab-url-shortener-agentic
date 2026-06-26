package com.mayank.shortener.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pure unit tests for {@link Base62ShortCodeGenerator}. No Spring, no database —
 * the generator is a pure function and is exercised in isolation.
 */
class Base62ShortCodeGeneratorTest {

    private final Base62ShortCodeGenerator generator = new Base62ShortCodeGenerator();

    @ParameterizedTest
    @CsvSource({
            "0,  0",
            "1,  1",
            "10, A",
            "35, Z",
            "36, a",
            "61, z",
            "62, 10",
            "63, 11",
    })
    void encodesKnownBoundaries(long id, String expected) {
        assertThat(generator.generate(id)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 61, 62, 63, 3843 /* 62^2-1 */, 3844 /* 62^2 */,
            1_000_000_000L, Long.MAX_VALUE})
    void encodeDecodeRoundTrips(long id) {
        String code = generator.generate(id);
        assertThat(generator.decode(code)).isEqualTo(id);
    }

    @Test
    void strictlyIncreasingIdsProduceDistinctCodes() {
        Set<String> codes = new HashSet<>();
        int count = 5_000;
        for (long id = 0; id < count; id++) {
            String code = generator.generate(id);
            assertThat(codes.add(code))
                    .as("code %s for id %d should be unique", code, id)
                    .isTrue();
        }
        assertThat(codes).hasSize(count); // collision-free by construction
    }

    @Test
    void isDeterministic() {
        assertThat(generator.generate(123_456_789L))
                .isEqualTo(generator.generate(123_456_789L));
    }

    @Test
    void generatedCodesUseOnlyUrlSafeCharacters() {
        for (long id = 0; id < 1_000; id++) {
            assertThat(generator.generate(id)).matches("[0-9A-Za-z]+");
        }
    }

    @Test
    void rejectsNegativeIds() {
        assertThatThrownBy(() -> generator.generate(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void decodeRejectsNonBase62Input() {
        assertThatThrownBy(() -> generator.decode("abc-123"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> generator.decode(""))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
