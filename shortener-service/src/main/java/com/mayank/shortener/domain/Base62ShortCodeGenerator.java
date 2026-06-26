package com.mayank.shortener.domain;

/**
 * Default {@link ShortCodeGenerator}: encodes an identifier as Base62 using the
 * URL-safe alphabet {@code [0-9A-Za-z]} (no padding, no reserved characters).
 *
 * <h2>Why a sequence + Base62 instead of random + collision-check</h2>
 * The id comes from a database sequence, so it is unique by construction.
 * Base62 encoding is an order-preserving <em>bijection</em> from {@code long} to
 * code, therefore the code is unique too — <strong>collision-free with zero
 * coordination</strong>. Concretely, versus the common "generate a random code,
 * then SELECT to see if it's taken, retry on clash" approach, this design has:
 * <ul>
 *   <li><strong>no extra DB round-trip</strong> — there is no existence check to
 *       perform, because a collision is impossible;</li>
 *   <li><strong>no retry loop under contention</strong> — random-and-check
 *       degrades exactly when the keyspace fills and writes are concurrent,
 *       which is when you can least afford added latency and lock churn;</li>
 *   <li>a deterministic, allocation-light, {@code O(log id)} pure function that
 *       is trivial to test and reason about.</li>
 * </ul>
 *
 * <h2>The trade-off: codes are enumerable</h2>
 * Because ids are sequential, the codes are sequential and therefore guessable.
 * An observer can walk {@code 1, 2, 3, …} (i.e. {@code "1", "2", …, "10", …}) to
 * discover every link and to infer total volume / growth rate. That is fine when
 * links are not secret, but it is a real information-leak if they are.
 *
 * <h2>Production mitigation if enumeration is a threat</h2>
 * Keep the collision-free property but break the ordering: encode a
 * <em>permuted</em> id rather than the raw id. Either
 * <ul>
 *   <li>apply a format-preserving permutation (a small Feistel network keyed with
 *       a secret, or an HMAC-derived salted mapping) to the sequence value before
 *       Base62-encoding it, or</li>
 *   <li>advance the sequence by a randomized step.</li>
 * </ul>
 * Both remain bijections — still no collisions, still no check-and-retry — but the
 * codes become unguessable. Crucially, that change lives entirely inside an
 * alternative {@link ShortCodeGenerator}; callers never change. That anticipated
 * swap is exactly why {@link ShortCodeGenerator} is an interface.
 *
 * <p>Custom aliases bypass this generator entirely: the caller supplies the code,
 * and uniqueness is enforced by the database's unique constraint rather than by
 * construction — a clash surfaces as {@link AliasAlreadyExistsException}.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class Base62ShortCodeGenerator implements ShortCodeGenerator {

    private static final String ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int BASE = ALPHABET.length(); // 62

    @Override
    public String generate(long id) {
        if (id < 0) {
            throw new IllegalArgumentException("id must be non-negative, was " + id);
        }
        if (id == 0) {
            return String.valueOf(ALPHABET.charAt(0));
        }
        // Build least-significant digit first, then reverse to most-significant first.
        StringBuilder sb = new StringBuilder();
        long remaining = id;
        while (remaining > 0) {
            sb.append(ALPHABET.charAt((int) (remaining % BASE)));
            remaining /= BASE;
        }
        return sb.reverse().toString();
    }

    /**
     * Inverse of {@link #generate(long)}: decode a Base62 code back to its id.
     *
     * <p>This is the algorithm-specific inverse and is intentionally <em>not</em>
     * on {@link ShortCodeGenerator} — a permuted or HMAC-based strategy need not
     * be reversible. It is useful for round-trip verification and for id-based
     * lookups that avoid hitting the string index.
     *
     * @throws IllegalArgumentException if {@code code} is null, empty, or contains
     *                                  a character outside the Base62 alphabet
     */
    public long decode(String code) {
        if (code == null || code.isEmpty()) {
            throw new IllegalArgumentException("code must be non-empty");
        }
        long value = 0;
        for (int i = 0; i < code.length(); i++) {
            int digit = ALPHABET.indexOf(code.charAt(i));
            if (digit < 0) {
                throw new IllegalArgumentException("not a Base62 code: " + code);
            }
            value = value * BASE + digit;
        }
        return value;
    }
}
