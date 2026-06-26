package com.mayank.shortener.repository;

import com.mayank.shortener.domain.ShortCodeGenerator;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistence adapter for inserting new {@link UrlEntity} rows. It exists to own
 * one piece of persistence mechanics the service cannot do itself: allocating the
 * id and deriving the generated short code from it.
 *
 * <p>The id is taken from {@code url_seq} <em>before</em> persist, so the id and
 * its Base62 code are both set on the row before the single INSERT (Hibernate
 * snapshots insert state at persist, so the code cannot be assigned afterwards).
 * {@code flush()} forces the INSERT — and any unique-constraint violation — to
 * surface here, inside this transaction, where {@code @Repository} translates it
 * into a Spring {@code DataIntegrityViolationException} for the service to handle.
 *
 * <p>No business rules live here — validation, normalization, idempotency and
 * alias-conflict decisions are all in the service layer.
 */
@Repository
public class UrlWriter {

    @PersistenceContext
    private EntityManager entityManager;

    private final ShortCodeGenerator shortCodeGenerator;

    public UrlWriter(ShortCodeGenerator shortCodeGenerator) {
        this.shortCodeGenerator = shortCodeGenerator;
    }

    /**
     * Insert a new row, allocating its id and (if not an alias) its generated
     * code. Throws {@code DataIntegrityViolationException} on a unique conflict.
     */
    @Transactional
    public UrlEntity insert(UrlEntity entity) {
        long id = nextId();
        entity.assignId(id);
        if (entity.getShortCode() == null) {
            entity.assignShortCode(shortCodeGenerator.generate(id));
        }
        entityManager.persist(entity);
        entityManager.flush(); // execute INSERT now so conflicts surface in this tx
        return entity;
    }

    private long nextId() {
        Number value = (Number) entityManager
                .createNativeQuery("select nextval('url_seq')")
                .getSingleResult();
        return value.longValue();
    }
}
