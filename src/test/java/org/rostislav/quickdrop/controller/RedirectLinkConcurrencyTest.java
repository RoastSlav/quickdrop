package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.interceptor.RateLimitInterceptor;
import org.rostislav.quickdrop.service.ShortLinkService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for redirect links over a real embedded server (RANDOM_PORT), so
 * simultaneous HTTP requests genuinely race against SQLite on both {@code /s/{code}/go} and
 * direct-redirect {@code /s/{code}}, and response headers pass through the real connector.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RedirectLinkConcurrencyTest extends ControllerTestSupport {

    @LocalServerPort
    private int port;

    @Autowired
    private ShortLinkService shortLinkService;

    @Autowired
    private RateLimitInterceptor rateLimiter;

    @Test
    void concurrentConfirmRequestsAgainstSingleUseLink_atMostOneRedirects() throws Exception {
        ensureAdminPasswordSet();
        // Public IP literal avoids external DNS lookup latency and offline failures.
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/one-use", null, 1, null, false, "127.0.0.1");

        List<Integer> statuses = fireConcurrentConfirms(link.code, 10);

        long redirects = statuses.stream().filter(status -> status == 302).count();
        assertEquals(1, redirects, "expected exactly one 302 redirect among " + statuses);
        RedirectLink reloaded = shareTokenRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(0, reloaded.remainingUses);
        assertEquals(1, reloaded.useCount);
    }

    @Test
    void concurrentConfirmRequestsAgainstThreeUseLink_exactlyThreeRedirect() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/three-use", null, 3, null, false, "127.0.0.1");

        List<Integer> statuses = fireConcurrentConfirms(link.code, 10);

        long redirects = statuses.stream().filter(status -> status == 302).count();
        assertEquals(3, redirects, "expected exactly three 302 redirects among " + statuses);
        RedirectLink reloaded = shareTokenRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(0, reloaded.remainingUses);
        assertEquals(3, reloaded.useCount);
    }

    @Test
    @DirtiesContext
    void concurrentDirectResolveWithInterstitialNever_atMostOneRedirects() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("NEVER"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/direct-one-use", null, 1, null, false, "127.0.0.1");

        List<Integer> statuses = fireConcurrentGets("/s/" + link.code, 10);

        long redirects = statuses.stream().filter(status -> status == 302).count();
        assertEquals(1, redirects, "expected exactly one 302 redirect among " + statuses);
        RedirectLink reloaded = shareTokenRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(0, reloaded.remainingUses);
        assertEquals(1, reloaded.useCount);
    }

    @Test
    @DirtiesContext
    void nonAsciiDestination_sendsPercentEncodedLocationHeader() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("NEVER"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/wiki/Пример", null, 1, null, false, "127.0.0.1");

        HttpResponse<Void> response = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(localUri("/s/" + link.code)).build(), HttpResponse.BodyHandlers.discarding());

        assertEquals(302, response.statusCode());
        assertEquals("https://93.184.216.34/wiki/%D0%9F%D1%80%D0%B8%D0%BC%D0%B5%D1%80",
                response.headers().firstValue("Location").orElse(null));
    }

    private URI localUri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private List<Integer> fireConcurrentGets(String path, int concurrency) throws Exception {
        return fireConcurrently(HttpRequest.newBuilder(localUri(path)).GET().build(), concurrency);
    }

    /** Opens the preview page once, then submits its Continue form concurrently. */
    private List<Integer> fireConcurrentConfirms(String code, int concurrency) throws Exception {
        HttpResponse<String> preview = HttpClient.newHttpClient()
                .send(HttpRequest.newBuilder(localUri("/s/" + code)).build(), HttpResponse.BodyHandlers.ofString());
        String cookie = preview.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith("XSRF-TOKEN="))
                .map(value -> value.split(";", 2)[0])
                .findFirst().orElseThrow();
        Matcher token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(preview.body());
        assertTrue(token.find(), "preview page must carry a CSRF token");
        // The preview counts against the same rate-limit bucket as the confirms.
        rateLimiter.resetLimits();

        HttpRequest confirm = HttpRequest.newBuilder(localUri("/s/" + code + "/go"))
                .header("Cookie", cookie)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("_csrf=" + token.group(1)))
                .build();
        return fireConcurrently(confirm, concurrency);
    }

    private List<Integer> fireConcurrently(HttpRequest request, int concurrency) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        try {
            List<Future<Integer>> futures = IntStream.range(0, concurrency)
                    .mapToObj(i -> executor.submit(() -> {
                        ready.countDown();
                        go.await();
                        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
                        return response.statusCode();
                    }))
                    .toList();

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(15, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            executor.shutdownNow();
        }
    }
}
