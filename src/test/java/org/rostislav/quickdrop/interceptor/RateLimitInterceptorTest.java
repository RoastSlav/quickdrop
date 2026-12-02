package org.rostislav.quickdrop.interceptor;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RateLimitInterceptor} is exercised directly against a mocked {@link ApplicationSettingsService}
 * with {@code trustedProxyEnabled=false}, so it resolves the client address from
 * {@link MockHttpServletRequest#getRemoteAddr()} exactly like the pre-refactor no-arg version did.
 */
class RateLimitInterceptorTest {

    private final ApplicationSettingsService applicationSettingsService = mock(ApplicationSettingsService.class);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor(applicationSettingsService);

    RateLimitInterceptorTest() {
        when(applicationSettingsService.isTrustedProxyEnabled()).thenReturn(false);
    }

    private MockHttpServletRequest requestFor(String uri, String remoteAddr) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setRequestURI(uri);
        request.setRemoteAddr(remoteAddr);
        return request;
    }

    @Test
    void tenRequestsPass_eleventhIsRateLimited() throws Exception {
        String uri = "/file/password";
        for (int i = 1; i <= 10; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            boolean allowed = interceptor.preHandle(requestFor(uri, "10.0.0.1"), response, new Object());
            assertTrue(allowed, "request " + i + " should be allowed");
        }

        MockHttpServletResponse eleventh = new MockHttpServletResponse();
        boolean allowed = interceptor.preHandle(requestFor(uri, "10.0.0.1"), eleventh, new Object());

        assertFalse(allowed, "11th request in the window must be rejected");
        assertEquals(429, eleventh.getStatus());
        assertEquals("60", eleventh.getHeader("Retry-After"));
    }

    @Test
    void groupsAreCountedIndependently() throws Exception {
        String remoteAddr = "10.0.0.2";
        for (int i = 1; i <= 10; i++) {
            interceptor.preHandle(requestFor("/file/password", remoteAddr), new MockHttpServletResponse(), new Object());
        }
        MockHttpServletResponse filePasswordEleventh = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/file/password", remoteAddr), filePasswordEleventh, new Object()));
        assertEquals(429, filePasswordEleventh.getStatus());

        // admin-login and share-download buckets for the SAME address must be unaffected.
        MockHttpServletResponse adminLogin = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(requestFor("/admin/password", remoteAddr), adminLogin, new Object()));

        MockHttpServletResponse shareDownload = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(requestFor("/share/abc123", remoteAddr), shareDownload, new Object()));
    }

    @Test
    void differentRemoteAddressesAreCountedIndependently() throws Exception {
        String uri = "/admin/password";
        for (int i = 1; i <= 10; i++) {
            interceptor.preHandle(requestFor(uri, "10.0.0.3"), new MockHttpServletResponse(), new Object());
        }
        MockHttpServletResponse blockedForFirstAddr = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor(uri, "10.0.0.3"), blockedForFirstAddr, new Object()));

        MockHttpServletResponse allowedForOtherAddr = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(requestFor(uri, "10.0.0.4"), allowedForOtherAddr, new Object()));
    }

    /**
     * The byte-serving endpoint must be throttled, not just the HTML share page: an
     * enumerator sweeping share tokens can call {@code /api/file/download/{token}}
     * directly and never touch {@code /share/**} at all.
     */
    @Test
    void downloadApiEndpoint_isRateLimited() throws Exception {
        String remoteAddr = "10.0.0.7";
        for (int i = 1; i <= 10; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertTrue(interceptor.preHandle(requestFor("/api/file/download/tok" + i, remoteAddr), response, new Object()),
                    "request " + i + " should be allowed");
        }

        MockHttpServletResponse eleventh = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/api/file/download/tok11", remoteAddr), eleventh, new Object()),
                "11th download attempt in the window must be rejected");
        assertEquals(429, eleventh.getStatus());
    }

    /**
     * Both routes consume the same share token, so they must draw on one bucket —
     * counting them separately would hand an enumerator two independent quotas.
     */
    @Test
    void sharePageAndDownloadApiShareOneBucket() throws Exception {
        String remoteAddr = "10.0.0.8";
        for (int i = 1; i <= 10; i++) {
            interceptor.preHandle(requestFor("/share/tok" + i, remoteAddr), new MockHttpServletResponse(), new Object());
        }

        MockHttpServletResponse viaDownloadApi = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/api/file/download/tok11", remoteAddr), viaDownloadApi, new Object()),
                "quota spent on /share/** must also block /api/file/download/**");
        assertEquals(429, viaDownloadApi.getStatus());
    }

    @Test
    void unclassifiedEndpoint_isNeverRateLimited() throws Exception {
        for (int i = 0; i < 20; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertTrue(interceptor.preHandle(requestFor("/file/upload", "10.0.0.5"), response, new Object()));
        }
    }

    @Test
    void percentEncodedPaths_shareBucketWithPlainPaths() throws Exception {
        String remoteAddr = "10.0.0.9";
        for (int i = 1; i <= 10; i++) {
            assertTrue(interceptor.preHandle(requestFor("/admin/password", remoteAddr), new MockHttpServletResponse(), new Object()));
        }

        MockHttpServletResponse encodedP = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/admin/%70assword", remoteAddr), encodedP, new Object()));
        assertEquals(429, encodedP.getStatus());

        MockHttpServletResponse encodedA = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/%61dmin/password", remoteAddr), encodedA, new Object()));
        assertEquals(429, encodedA.getStatus());
    }

    @Test
    void bestMatchingPatternAttribute_classifiesEncodedRawUri() throws Exception {
        String remoteAddr = "10.0.0.10";
        for (int i = 1; i <= 10; i++) {
            assertTrue(interceptor.preHandle(requestFor("/file/password", remoteAddr), new MockHttpServletResponse(), new Object()));
        }

        MockHttpServletRequest encoded = requestFor("/file/%70assword", remoteAddr);
        encoded.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/file/password");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(encoded, response, new Object()));
        assertEquals(429, response.getStatus());
    }

    @Test
    void getRequestsOnPasswordForms_doNotConsumeLoginBudget() throws Exception {
        String remoteAddr = "10.0.0.11";
        for (int i = 0; i < 15; i++) {
            MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/admin/password");
            getReq.setRequestURI("/admin/password");
            getReq.setRemoteAddr(remoteAddr);
            assertTrue(interceptor.preHandle(getReq, new MockHttpServletResponse(), new Object()));
        }
        // Full 10 POST attempts remain available after GET form loads.
        for (int i = 1; i <= 10; i++) {
            assertTrue(interceptor.preHandle(requestFor("/admin/password", remoteAddr), new MockHttpServletResponse(), new Object()));
        }
        MockHttpServletResponse eleventh = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor("/admin/password", remoteAddr), eleventh, new Object()));
        assertEquals(429, eleventh.getStatus());
    }

    @Test
    void shortLinkQrEndpoints_shareShortlinkResolveBucket() throws Exception {
        String remoteAddr = "10.0.0.12";
        for (int i = 1; i <= 10; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/s/code" + i);
            req.setRequestURI("/s/code" + i);
            req.setRemoteAddr(remoteAddr);
            assertTrue(interceptor.preHandle(req, new MockHttpServletResponse(), new Object()));
        }

        MockHttpServletRequest qrSvg = new MockHttpServletRequest("GET", "/api/link/code11/qr.svg");
        qrSvg.setRequestURI("/api/link/code11/qr.svg");
        qrSvg.setRemoteAddr(remoteAddr);
        MockHttpServletResponse svgResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(qrSvg, svgResp, new Object()));
        assertEquals(429, svgResp.getStatus());

        MockHttpServletRequest qrPng = new MockHttpServletRequest("GET", "/api/%6cink/code12/qr.png");
        qrPng.setRequestURI("/api/%6cink/code12/qr.png");
        qrPng.setRemoteAddr(remoteAddr);
        MockHttpServletResponse pngResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(qrPng, pngResp, new Object()));
        assertEquals(429, pngResp.getStatus());
    }

    /**
     * Backdates the internal {@code windowStart} via reflection instead of a real
     * {@code Thread.sleep(60000)}.
     */
    @Test
    void windowResetsAfterSixtySeconds_viaBackdatedWindowStart() throws Exception {
        String uri = "/file/password";
        String remoteAddr = "10.0.0.6";
        for (int i = 1; i <= 10; i++) {
            interceptor.preHandle(requestFor(uri, remoteAddr), new MockHttpServletResponse(), new Object());
        }
        MockHttpServletResponse blocked = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(requestFor(uri, remoteAddr), blocked, new Object()));

        backdateWindowStart(remoteAddr + ":file-password", 61_000L);

        MockHttpServletResponse afterReset = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(requestFor(uri, remoteAddr), afterReset, new Object()),
                "a new 60s window should reset the counter");
    }

    @SuppressWarnings("unchecked")
    private void backdateWindowStart(String key, long millisAgo) throws Exception {
        Field entriesField = RateLimitInterceptor.class.getDeclaredField("entries");
        entriesField.setAccessible(true);
        Map<String, Object> entries = (Map<String, Object>) entriesField.get(interceptor);
        Object entry = entries.get(key);
        assertNotNull(entry, "expected an existing rate-limit bucket for " + key);

        Field windowStartField = entry.getClass().getDeclaredField("windowStart");
        windowStartField.setAccessible(true);
        AtomicLong windowStart = (AtomicLong) windowStartField.get(entry);
        windowStart.set(System.currentTimeMillis() - millisAgo);
    }
}
