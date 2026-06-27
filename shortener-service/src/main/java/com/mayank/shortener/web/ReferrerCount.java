package com.mayank.shortener.web;

/**
 * A referrer and how many clicks came from it.
 */
public record ReferrerCount(String referrer, long count) {
}
