package com.mayank.shortener.domain;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Validates and normalizes a user-supplied URL. Pure (no framework deps); the
 * only collaborator is {@link SsrfGuard}.
 *
 * <h2>Accepted</h2>
 * Absolute {@code http}/{@code https} URLs with a host that passes the SSRF guard.
 *
 * <h2>Normalization (this defines "identical" for idempotent create)</h2>
 * Two inputs are the same canonical URL iff they normalize to the same string.
 * The rules, deliberately conservative:
 * <ol>
 *   <li>trim surrounding whitespace;</li>
 *   <li>lowercase the scheme;</li>
 *   <li>lowercase the host (DNS is case-insensitive);</li>
 *   <li>drop the default port ({@code :80} for http, {@code :443} for https);</li>
 *   <li>drop any fragment ({@code #…} is never sent to the server);</li>
 *   <li>drop userinfo ({@code user:pass@});</li>
 *   <li>empty path becomes {@code /};</li>
 *   <li>path and query are preserved verbatim otherwise — case- and
 *       order-sensitive, because they can be semantically significant.</li>
 * </ol>
 * We intentionally do <em>not</em> reorder query parameters, decode/re-encode
 * percent-escapes, or strip trailing slashes — those can change meaning, so
 * treating such variants as distinct is the safe default.
 */
public class UrlValidator {

    private static final int MAX_LENGTH = 2048;

    private final SsrfGuard ssrfGuard;

    public UrlValidator(SsrfGuard ssrfGuard) {
        this.ssrfGuard = ssrfGuard;
    }

    /**
     * @return the validated, normalized URL plus its host
     * @throws InvalidUrlException if the URL is malformed or not http/https
     * @throws UnsafeUrlException  if the host is disallowed (SSRF)
     */
    public ValidatedUrl validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new InvalidUrlException("URL must not be blank");
        }
        if (rawUrl.length() > MAX_LENGTH) {
            throw new InvalidUrlException("URL exceeds " + MAX_LENGTH + " characters");
        }

        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException e) {
            throw new InvalidUrlException("URL is malformed");
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new InvalidUrlException("URL must be absolute with a scheme");
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new InvalidUrlException("Only http and https URLs are allowed");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidUrlException("URL must have a valid host");
        }
        host = host.toLowerCase(Locale.ROOT);

        ssrfGuard.check(host); // throws UnsafeUrlException if disallowed

        int defaultPort = scheme.equals("http") ? 80 : 443;
        int port = uri.getPort();
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = uri.getRawQuery();

        StringBuilder sb = new StringBuilder()
                .append(scheme).append("://").append(host);
        if (port != -1 && port != defaultPort) {
            sb.append(':').append(port);
        }
        sb.append(path);
        if (query != null) {
            sb.append('?').append(query);
        }

        String normalized = sb.toString();
        if (normalized.length() > MAX_LENGTH) {
            throw new InvalidUrlException("Normalized URL exceeds " + MAX_LENGTH + " characters");
        }
        return new ValidatedUrl(normalized, host);
    }

    /** A validated, normalized URL and the host it targets. */
    public record ValidatedUrl(String normalized, String host) {
    }
}
