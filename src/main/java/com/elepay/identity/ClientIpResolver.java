package com.elepay.identity;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;

/**
 * Client address for IP allowlists. {@code X-Forwarded-For} is honored only when the immediate
 * peer is on an explicit trusted-proxy list. Loopback is not trusted unless it is listed.
 */
public final class ClientIpResolver {
    private ClientIpResolver() {}

    public static String resolve(HttpServletRequest request, String trustedProxies) {
        String remote = request.getRemoteAddr();
        if (remote != null && isTrustedProxy(remote, trustedProxies)) {
            java.util.Enumeration<String> headerValues = request.getHeaders("X-Forwarded-For");
            if (headerValues != null) {
                java.util.List<String> hops = new java.util.ArrayList<>();
                while (headerValues.hasMoreElements()) {
                    String header = headerValues.nextElement();
                    if (header == null || header.isBlank()) continue;
                    for (String part : header.split(",")) {
                        String hop = part.trim();
                        if (!hop.isEmpty()) hops.add(hop);
                    }
                }
                // Walk RIGHT to LEFT across all header lines in arrival order so attacker-prepended
                // headers/hops cannot spoof the client IP behind multi-header proxies.
                for (int i = hops.size() - 1; i >= 0; i--) {
                    String hop = hops.get(i);
                    if (!isValidIpLiteral(hop)) continue;
                    if (!isTrustedProxy(hop, trustedProxies)) {
                        return hop;
                    }
                }
            }
        }
        return remote;
    }

    private static boolean isValidIpLiteral(String candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.length() > 45) return false;
        if (candidate.indexOf(':') >= 0) {
            return candidate.matches("[0-9a-fA-F:]+(\\.[0-9]{1,3}){0,3}") && !candidate.startsWith(":::");
        }
        String[] parts = candidate.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) return false;
            for (int i = 0; i < part.length(); i++) {
                if (part.charAt(i) < '0' || part.charAt(i) > '9') return false;
            }
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    public static boolean isTrustedProxy(String remoteAddr, String trustedProxies) {
        if (remoteAddr == null || trustedProxies == null || trustedProxies.isBlank()) return false;
        List<String> trusted = Arrays.stream(trustedProxies.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        for (String spec : trusted) {
            if (spec.equals(remoteAddr)) return true;
            try {
                if (CidrBlock.parse(spec).contains(remoteAddr)) return true;
            } catch (IllegalArgumentException ignored) {
                // A bare address that did not match is not a CIDR.
            }
        }
        return false;
    }
}
