package org.rostislav.quickdrop.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.rostislav.quickdrop.service.ShortCodeService;
import org.rostislav.quickdrop.util.FileUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Rate-limiting interceptor that enforces a sliding-window request limit per
 * client address and endpoint group.
 *
 * <p>Classified endpoint groups:
 * <ul>
 *   <li>{@code /file/password} (non-GET/HEAD/OPTIONS) → {@code file-password}</li>
 *   <li>{@code /admin/password} (non-GET/HEAD/OPTIONS) → {@code admin-login}</li>
 *   <li>{@code /share/**} and {@code /api/file/download/**} → {@code share-download}
 *       (one shared bucket — both consume the same share token)</li>
 *   <li>{@code /api/link} → {@code shortlink-create}</li>
 *   <li>{@code /s/**} and {@code /api/link/{code}/qr.{svg,png}} → {@code shortlink-resolve}
 *       (one shared bucket — all resolve a short code and act as an existence check)</li>
 * </ul>
 *
 * <p>Window: 60 seconds, limit: 10 attempts per (clientAddr, endpointGroup). Exceeding the
 * limit yields HTTP 429 with a {@code Retry-After: 60} header.
 *
 * <p>The client address is resolved via {@link FileUtils#getRequesterInfo}, which only honours
 * {@code X-Forwarded-For}/{@code X-Real-IP} when {@code trustedProxyEnabled} is set — otherwise
 * every request behind an untrusted proxy would key on the proxy's own address, letting one
 * abuser exhaust the quota for every user.
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final int WINDOW_SECONDS = 60;
    private static final int MAX_ATTEMPTS = 10;

    private final ApplicationSettingsService applicationSettingsService;

    /** Tracks (count, windowStart) per "clientAddr:endpointGroup" key. */
    private final ConcurrentHashMap<String, RateLimitEntry> entries = new ConcurrentHashMap<>();

    public RateLimitInterceptor(ApplicationSettingsService applicationSettingsService) {
        this.applicationSettingsService = applicationSettingsService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        String path = InterceptorPathUtils.resolveMatchedPatternOrPath(request);
        String group = classifyEndpoint(request.getMethod(), path);
        if (group == null) {
            return true;
        }

        String clientAddr = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled()).ipAddress();
        String key = clientAddr + ":" + group;
        long now = System.currentTimeMillis();
        RateLimitEntry entry = entries.computeIfAbsent(key, k -> new RateLimitEntry(now));

        synchronized (entry) {
            long windowStart = entry.windowStart.get();
            if (now - windowStart > WINDOW_SECONDS * 1000L) {
                entry.count.set(0);
                entry.windowStart.set(now);
            }

            int count = entry.count.incrementAndGet();
            if (count > MAX_ATTEMPTS) {
                response.setStatus(429);
                response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
                return false;
            }
        }

        return true;
    }

    /**
     * Clears all rate-limit buckets.
     *
     * <p>Exists for tests: this interceptor is a singleton, so its counters otherwise
     * persist across test methods sharing a Spring context, and a suite that legitimately
     * makes more than {@value #MAX_ATTEMPTS} requests to one endpoint group within the
     * window starts seeing 429s that have nothing to do with what's under test.
     */
    public void resetLimits() {
        entries.clear();
    }

    /**
     * Classifies the canonical matched pattern or decoded path into an endpoint group, or
     * returns {@code null} if the request should not be rate-limited.
     */
    private String classifyEndpoint(String method, String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        if (path.equals("/file/password") || path.startsWith("/file/password/")) {
            return isReadOnlyMethod(method) ? null : "file-password";
        }
        if (path.equals("/admin/password") || path.startsWith("/admin/password/")) {
            return isReadOnlyMethod(method) ? null : "admin-login";
        }
        // Grouped with /share/** on purpose: both take the same share token, so counting
        // them separately would hand an enumerator two independent quotas for one secret.
        // /api/file/download/** must be listed explicitly — it is the endpoint that
        // actually streams bytes, and it is reachable without ever touching /share/**,
        // so limiting only the HTML page left the byte-serving path unthrottled.
        if (path.startsWith("/share/") || path.startsWith("/api/file/download/")) {
            return "share-download";
        }
        if (path.equals("/api/link")) {
            return "shortlink-create";
        }
        // /api/link/{code}/qr.{svg,png} also resolves any short code to 200 vs 404, so it
        // shares the shortlink-resolve bucket to prevent unthrottled code enumeration.
        if (path.startsWith("/" + ShortCodeService.DEFAULT_PATH_PREFIX + "/")
                || (path.startsWith("/api/link/") && (path.endsWith("/qr.svg") || path.endsWith("/qr.png")))) {
            return "shortlink-resolve";
        }
        return null;
    }

    private static boolean isReadOnlyMethod(String method) {
        return "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
    }

    private static class RateLimitEntry {
        final AtomicInteger count = new AtomicInteger(0);
        final AtomicLong windowStart;

        RateLimitEntry(long initialWindowStart) {
            this.windowStart = new AtomicLong(initialWindowStart);
        }
    }
}
