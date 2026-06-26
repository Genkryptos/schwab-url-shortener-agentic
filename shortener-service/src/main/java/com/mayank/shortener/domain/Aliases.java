package com.mayank.shortener.domain;

import java.util.regex.Pattern;

/**
 * Validation rules for caller-supplied custom aliases. Pure, no framework deps.
 *
 * <h2>Why a minimum length of 8</h2>
 * Custom aliases and generated codes share one unique {@code short_code}
 * namespace, so they must never collide. Generated codes are Base62 of a
 * sequence id and stay <strong>≤ 7 characters</strong> until the id exceeds
 * {@code 62^7 ≈ 3.5×10^12}. Requiring aliases to be <strong>≥ 8 characters</strong>
 * makes the two sets disjoint <em>by length</em> — so a generated code can never
 * steal a previously claimed alias, and we need no extra lookups or retries to
 * guarantee it.
 *
 * <p><b>When I'd revisit:</b> if total links ever approach 62^7, generated codes
 * grow to 8 chars and this length-based separation breaks down; at that scale I'd
 * switch to explicit namespacing (e.g. a reserved character class for generated
 * codes, or a keyed permutation) rather than relying on length.
 */
public final class Aliases {

    /** Generated codes are at most this many characters for the first 62^7 ids. */
    public static final int MAX_GENERATED_CODE_LENGTH = 7;
    public static final int MIN_ALIAS_LENGTH = MAX_GENERATED_CODE_LENGTH + 1; // 8
    public static final int MAX_ALIAS_LENGTH = 16; // matches short_code column

    private static final Pattern VALID =
            Pattern.compile("[0-9A-Za-z_-]{" + MIN_ALIAS_LENGTH + "," + MAX_ALIAS_LENGTH + "}");

    private Aliases() {
    }

    /** @throws InvalidAliasException if the alias is the wrong length or charset. */
    public static void validate(String alias) {
        if (alias == null || !VALID.matcher(alias).matches()) {
            throw new InvalidAliasException(
                    "Alias must be " + MIN_ALIAS_LENGTH + "–" + MAX_ALIAS_LENGTH
                            + " characters of [0-9A-Za-z_-]");
        }
    }
}
