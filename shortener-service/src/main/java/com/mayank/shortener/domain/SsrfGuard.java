package com.mayank.shortener.domain;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Rejects user-supplied hosts that point at internal/SSRF-prone targets.
 *
 * <p>Pure and deterministic: it inspects the host <em>string</em> and, for IP
 * literals, the parsed address — it does <strong>not</strong> perform DNS
 * resolution, so it never makes a network call and unit tests stay hermetic.
 *
 * <p>Blocked:
 * <ul>
 *   <li>names: {@code localhost}, {@code *.localhost}, {@code *.internal},
 *       {@code *.local};</li>
 *   <li>IPv4/IPv6 literals that are any-local ({@code 0.0.0.0}/{@code ::}),
 *       loopback ({@code 127.0.0.0/8}, {@code ::1}), link-local
 *       ({@code 169.254.0.0/16} incl. cloud metadata, {@code fe80::/10}),
 *       site-local / RFC1918 ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}),
 *       or IPv6 unique-local ({@code fc00::/7}).</li>
 * </ul>
 *
 * <p><b>When I'd add more:</b> a hostname can still resolve to a private address
 * (DNS rebinding). We don't fetch user URLs server-side yet, so the residual risk
 * is limited; if/when we add link unfurling or any server-side fetch, this guard
 * should additionally resolve the host and re-check every resolved address (and
 * pin it for the actual connection) to close the resolve-time/connect-time gap.
 */
public class SsrfGuard {

    private static final Pattern IPV4 = Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}");

    /** @throws UnsafeUrlException if the host is disallowed. */
    public void check(String host) {
        if (isBlocked(host)) {
            throw new UnsafeUrlException(host);
        }
    }

    public boolean isBlocked(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1); // strip IPv6 brackets
        }
        if (h.equals("localhost")
                || h.endsWith(".localhost")
                || h.endsWith(".internal")
                || h.endsWith(".local")) {
            return true;
        }
        if (isIpLiteral(h)) {
            InetAddress address;
            try {
                address = InetAddress.getByName(h); // literal -> no DNS lookup
            } catch (UnknownHostException e) {
                return true; // unparseable literal: reject rather than guess
            }
            return address.isAnyLocalAddress()
                    || address.isLoopbackAddress()
                    || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress()
                    || isUniqueLocalIpv6(address);
        }
        return false; // a resolvable hostname; see "When I'd add more"
    }

    private static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || IPV4.matcher(host).matches();
    }

    private static boolean isUniqueLocalIpv6(InetAddress address) {
        byte[] bytes = address.getAddress();
        // fc00::/7  -> high 7 bits are 1111 110x
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
    }
}
