package org.rostislav.quickdrop.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AppPasswordRateLimitFilterTest {

    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final AppPasswordRateLimitFilter filter = new AppPasswordRateLimitFilter(settings, "/password/login");

    AppPasswordRateLimitFilterTest() {
        when(settings.isTrustedProxyEnabled()).thenReturn(false);
    }

    private MockHttpServletRequest postLogin(String remoteAddr) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/password/login");
        req.setServletPath("/password/login");
        req.setRemoteAddr(remoteAddr);
        return req;
    }

    @Test
    void differentClientAddresses_areCountedIndependently() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        for (int i = 1; i <= 10; i++) {
            filter.doFilter(postLogin("10.0.0.1"), new MockHttpServletResponse(), chain);
        }

        MockHttpServletResponse blocked = new MockHttpServletResponse();
        filter.doFilter(postLogin("10.0.0.1"), blocked, chain);
        assertEquals(429, blocked.getStatus());

        MockHttpServletResponse otherClient = new MockHttpServletResponse();
        filter.doFilter(postLogin("10.0.0.2"), otherClient, chain);
        assertEquals(200, otherClient.getStatus());
        verify(chain, times(11)).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void untrustedProxy_ignoresSpoofedXForwardedFor() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        for (int i = 1; i <= 10; i++) {
            MockHttpServletRequest req = postLogin("10.0.0.3");
            req.addHeader("X-Forwarded-For", "198.51.100." + i);
            filter.doFilter(req, new MockHttpServletResponse(), chain);
        }

        MockHttpServletRequest eleventh = postLogin("10.0.0.3");
        eleventh.addHeader("X-Forwarded-For", "198.51.100.99");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(eleventh, resp, chain);
        assertEquals(429, resp.getStatus());
        verify(chain, times(10)).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void trustedProxy_keysOnFirstXForwardedForHop() throws Exception {
        when(settings.isTrustedProxyEnabled()).thenReturn(true);
        FilterChain chain = mock(FilterChain.class);
        for (int i = 1; i <= 10; i++) {
            MockHttpServletRequest req = postLogin("10.0.0.4");
            req.addHeader("X-Forwarded-For", "203.0.113.5, 10.0.0.4");
            filter.doFilter(req, new MockHttpServletResponse(), chain);
        }

        MockHttpServletRequest blockedReq = postLogin("10.0.0.4");
        blockedReq.addHeader("X-Forwarded-For", "203.0.113.5");
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        filter.doFilter(blockedReq, blocked, chain);
        assertEquals(429, blocked.getStatus());

        MockHttpServletRequest otherClient = postLogin("10.0.0.4");
        otherClient.addHeader("X-Forwarded-For", "203.0.113.6");
        MockHttpServletResponse allowed = new MockHttpServletResponse();
        filter.doFilter(otherClient, allowed, chain);
        assertEquals(200, allowed.getStatus());
    }

    @Test
    void windowResetsAfterSixtySeconds() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        for (int i = 1; i <= 10; i++) {
            filter.doFilter(postLogin("10.0.0.5"), new MockHttpServletResponse(), chain);
        }
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        filter.doFilter(postLogin("10.0.0.5"), blocked, chain);
        assertEquals(429, blocked.getStatus());

        backdateWindowStart("10.0.0.5", 61_000L);

        FilterChain afterResetChain = mock(FilterChain.class);
        MockHttpServletResponse afterReset = new MockHttpServletResponse();
        filter.doFilter(postLogin("10.0.0.5"), afterReset, afterResetChain);
        assertEquals(200, afterReset.getStatus());
        verify(afterResetChain, times(1)).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void nonLoginPath_passesThroughUnthrottled() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        for (int i = 0; i < 15; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/password/login");
            req.setServletPath("/password/login");
            req.setRemoteAddr("10.0.0.6");
            filter.doFilter(req, new MockHttpServletResponse(), chain);
        }
        verify(chain, times(15)).doFilter(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        verify(settings, never()).isTrustedProxyEnabled();
    }

    @SuppressWarnings("unchecked")
    private void backdateWindowStart(String key, long millisAgo) throws Exception {
        Field entriesField = AppPasswordRateLimitFilter.class.getDeclaredField("entries");
        entriesField.setAccessible(true);
        Map<String, Object> entries = (Map<String, Object>) entriesField.get(filter);
        Object entry = entries.get(key);
        assertNotNull(entry, "expected an existing rate-limit bucket for " + key);

        Field windowStartField = entry.getClass().getDeclaredField("windowStart");
        windowStartField.setAccessible(true);
        AtomicLong windowStart = (AtomicLong) windowStartField.get(entry);
        windowStart.set(System.currentTimeMillis() - millisAgo);
    }
}
