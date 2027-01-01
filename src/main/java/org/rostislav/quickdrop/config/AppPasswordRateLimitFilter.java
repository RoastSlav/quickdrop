package org.rostislav.quickdrop.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.rostislav.quickdrop.util.ClientAddresses;
import org.rostislav.quickdrop.util.FileUtils;
import org.rostislav.quickdrop.util.RateLimiter;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Per-minute rate limiter for site-wide app-password logins ({@code POST /password/login}).
 *
 * <p>Spring Security's {@code UsernamePasswordAuthenticationFilter} intercepts form-login
 * submissions inside the security filter chain before {@code DispatcherServlet} or MVC
 * {@code HandlerInterceptor}s run, so {@link org.rostislav.quickdrop.interceptor.RateLimitInterceptor}
 * never sees them. Registered directly before {@code UsernamePasswordAuthenticationFilter}
 * using the same {@link PathPatternRequestMatcher} machinery (matching decoded paths) so
 * percent-encoded variants such as {@code /password/%6cogin} share the exact same bucket.
 */
public class AppPasswordRateLimitFilter extends OncePerRequestFilter {

    private static final int MAX_ATTEMPTS = 10;

    private final ApplicationSettingsService applicationSettingsService;
    private final RequestMatcher loginMatcher;
    private final RateLimiter limiter = new RateLimiter(MAX_ATTEMPTS);

    public AppPasswordRateLimitFilter(ApplicationSettingsService applicationSettingsService, String loginPath) {
        this.applicationSettingsService = applicationSettingsService;
        this.loginMatcher = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, loginPath);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!loginMatcher.matches(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientAddr = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled()).ipAddress();
        if (!limiter.tryAcquire(ClientAddresses.rateLimitKey(clientAddr))) {
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(RateLimiter.WINDOW_SECONDS));
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** Clears all rate-limit buckets (for test isolation). */
    public void resetLimits() {
        limiter.reset();
    }
}
