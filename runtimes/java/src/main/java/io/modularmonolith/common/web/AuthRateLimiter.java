package io.modularmonolith.common.web;

import io.modularmonolith.common.TrustedProxies;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Fixed-window rate limit per client IP on {@code POST /api/users/login} and {@code /api/users/register}
 * ({@code RateLimiting__AuthPermitLimit} per {@code RateLimiting__AuthWindowSeconds}). Over the limit the
 * request gets {@code 429} problem+json with {@code Retry-After}.
 */
public final class AuthRateLimiter extends OncePerRequestFilter {
    private static final Set<String> LIMITED_PATHS = Set.of("/api/users/login", "/api/users/register");

    private record Window(long startNanos, int count) {
    }

    private final int permits;
    private final long windowNanos;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final TrustedProxies trustedProxies;

    public AuthRateLimiter(int permits, Duration window) {
        this(permits, window, TrustedProxies.loopbackOnly());
    }

    public AuthRateLimiter(int permits, Duration window, TrustedProxies trustedProxies) {
        this.trustedProxies = trustedProxies;
        this.permits = Math.max(1, permits);
        this.windowNanos = Math.max(1, window.toNanos());
    }

    /** Takes a permit for {@code key}; returns 0 when allowed, otherwise the seconds until the window resets. */
    public long tryAcquire(String key, long nowNanos) {
        if (windows.size() > 10_000) {
            windows.values().removeIf(w -> nowNanos - w.startNanos() >= windowNanos);
        }
        Window updated = windows.compute(key, (k, w) -> w == null || nowNanos - w.startNanos() >= windowNanos
                ? new Window(nowNanos, 1)
                : new Window(w.startNanos(), w.count() + 1));
        if (updated.count() <= permits) {
            return 0;
        }
        long remaining = windowNanos - (nowNanos - updated.startNanos());
        return Math.max(1, (remaining + 999_999_999L) / 1_000_000_000L);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !LIMITED_PATHS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String client = trustedProxies.clientIp(request.getRemoteAddr(), request.getHeader("X-Forwarded-For"));
        long retryAfter = tryAcquire(client, System.nanoTime());
        if (retryAfter == 0) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(retryAfter));
        response.setContentType("application/problem+json");
        response.getOutputStream().write(("{\"type\":\"https://tools.ietf.org/html/rfc6585#section-4\","
                + "\"title\":\"Too many requests\",\"status\":429,"
                + "\"detail\":\"Too many attempts. Try again later.\"}").getBytes(StandardCharsets.UTF_8));
    }
}
