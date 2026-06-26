package com.mayank.shortener.domain;

/**
 * Raised when a caller-supplied custom alias collides with an existing short
 * code.
 *
 * <p>Custom aliases bypass {@link ShortCodeGenerator} — they are not generated,
 * so they are not collision-free by construction. Uniqueness is therefore
 * enforced by the database's unique constraint, and the resulting integrity
 * violation is translated (in the persistence/service layer) into this typed,
 * domain-level exception so callers can react to "that alias is taken" without
 * depending on JDBC/JPA error types.
 *
 * <p>Pure domain type — no framework dependencies. Unchecked because it
 * represents a caller input conflict surfaced from a lower layer.
 */
public class AliasAlreadyExistsException extends RuntimeException {

    private final String alias;

    public AliasAlreadyExistsException(String alias) {
        super("Alias already exists: " + alias);
        this.alias = alias;
    }

    public AliasAlreadyExistsException(String alias, Throwable cause) {
        super("Alias already exists: " + alias, cause);
        this.alias = alias;
    }

    /** The alias that was rejected. */
    public String alias() {
        return alias;
    }
}
