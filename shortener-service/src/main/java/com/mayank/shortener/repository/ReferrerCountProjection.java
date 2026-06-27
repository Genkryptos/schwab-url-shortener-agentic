package com.mayank.shortener.repository;

/**
 * Aggregated referrer count, used for the "top referrers" stats query.
 */
public interface ReferrerCountProjection {

    String getReferrer();

    long getCount();
}
