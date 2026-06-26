package com.mayank.shortener.domain;

/**
 * Strategy for turning a unique, monotonically increasing identifier (a Postgres
 * sequence value) into a short, URL-safe code.
 *
 * <h2>Why this interface exists (and almost nothing else does)</h2>
 * This codebase deliberately avoids speculative interfaces — most collaborators
 * are concrete until a second implementation actually shows up. Code generation
 * is the <em>one</em> seam where early abstraction is justified, because we
 * already know the algorithm will change:
 *
 * <ul>
 *   <li>The default {@link Base62ShortCodeGenerator} is collision-free but
 *       <strong>enumerable</strong> — sequential ids produce guessable codes.</li>
 *   <li>The moment enumeration becomes a threat, the mitigation is to swap in a
 *       different bijection (a Feistel/HMAC-permuted id, a salted scheme, or a
 *       randomized step) — see {@link Base62ShortCodeGenerator}'s notes.</li>
 * </ul>
 *
 * Keeping callers behind this interface makes that swap a one-line wiring change
 * with zero ripple into the service or web layers. That known, concrete future
 * change is what earns the abstraction here — not a "might need it someday".
 *
 * <p>Implementations must be <strong>pure functions</strong>: deterministic,
 * side-effect-free, thread-safe, and free of any framework dependency.
 */
public interface ShortCodeGenerator {

    /**
     * Generate the short code for the given identifier.
     *
     * @param id a unique, non-negative identifier (e.g. a Postgres sequence value);
     *           uniqueness of {@code id} guarantees uniqueness of the returned code
     * @return a URL-safe short code
     * @throws IllegalArgumentException if {@code id} is negative
     */
    String generate(long id);
}
