/**
 * Domain layer: pure model types (entities as domain concepts, value objects,
 * domain services and invariants).
 *
 * <p>Kept free of framework leakage where avoidable — no Spring stereotypes and
 * no JPA annotations on these types. Persistence mapping lives in
 * {@link com.mayank.shortener.repository}; the domain stays plain Java.
 */
package com.mayank.shortener.domain;
