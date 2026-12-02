package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.RedirectLink;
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
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end concurrency regression tests for limited-use redirect links over a real
 * embedded server (RANDOM_PORT) so simultaneous HTTP requests genuinely race against
 * SQLite on both {@code /s/{code}/go} and direct-redirect {@code /s/{code}}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RedirectLinkConcurrencyTest extends ControllerTestSupport {

    @LocalServerPort
    private int port;

    @Autowired
    private ShortLinkService shortLinkService;

    @Test
    void concurrentConfirmRequestsAgainstSingleUseLink_atMostOneRedirects() throws Exception {
        ensureAdminPasswordSet();
        // Public IP literal avoids external DNS lookup latency and offline failures.
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/one-use", null, 1, null, false, "127.0.0.1");

        List<Integer> statuses = fireConcurrentGets("/s/" + link.code + "/go", 10);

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

        List<Integer> statuses = fireConcurrentGets("/s/" + link.code + "/go", 10);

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

    private List<Integer> fireConcurrentGets(String path, int concurrency) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        URI uri = URI.create("http://127.0.0.1:" + port + path);

        try {
            List<Future<Integer>> futures = IntStream.range(0, concurrency)
                    .mapToObj(i -> executor.submit(() -> {
                        ready.countDown();
                        go.await();
                        HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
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
