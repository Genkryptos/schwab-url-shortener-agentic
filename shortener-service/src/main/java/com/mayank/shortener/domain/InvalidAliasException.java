package com.mayank.shortener.domain;

/**
 * A caller-supplied custom alias is structurally invalid (wrong length or
 * charset). Maps to HTTP 400. Distinct from {@link AliasAlreadyExistsException},
 * which is a uniqueness conflict on a structurally valid alias.
 * Pure domain type — no framework deps.
 */
public class InvalidAliasException extends RuntimeException {

    public InvalidAliasException(String message) {
        super(message);
    }
}
