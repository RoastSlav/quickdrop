package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.StoredFile;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Full-stack (embedded Tomcat) regression tests verifying that percent-encoded request URIs
 * cannot bypass {@link org.rostislav.quickdrop.interceptor.RateLimitInterceptor}, and that
 * short-link QR endpoints share the {@code shortlink-resolve} quota.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RateLimitEncodedPathIntegrationTest extends ControllerTestSupport {

    private static final Pattern CSRF_INPUT = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");

    @LocalServerPort
    private int port;

    @Test
    void adminPassword_encodedPathSharesBucketAndGetDoesNotConsumeBudget() throws Exception {
        ensureAdminPasswordSet();
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        // GET /admin/password fetches the masked CSRF token without consuming POST login budget.
        HttpResponse<String> getForm = client.send(
                HttpRequest.newBuilder(uri("/admin/password")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getForm.statusCode());
        String csrf = extractCsrfToken(getForm.body());
        assertNotNull(csrf, "expected masked _csrf token in GET /admin/password form");

        for (int i = 1; i <= 10; i++) {
            HttpResponse<String> resp = postForm(client, "/admin/password", csrf, "password=wrong-" + i);
            assertEquals(302, resp.statusCode(), "attempt " + i + " should reach controller and redirect");
        }

        assertEquals(429, postForm(client, "/admin/password", csrf, "password=wrong-11").statusCode());
        assertEquals(429, postForm(client, "/admin/%70assword", csrf, "password=wrong-12").statusCode(),
                "percent-encoded /admin/%70assword must share the admin-login bucket");
        assertEquals(429, postForm(client, "/%61dmin/password", csrf, "password=wrong-13").statusCode(),
                "percent-encoded /%61dmin/password must share the admin-login bucket");
    }

    @Test
    void filePassword_encodedPathSharesBucket() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("protected.txt", "secret".getBytes(), "correct-pw");
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        HttpResponse<String> getForm = client.send(
                HttpRequest.newBuilder(uri("/file/password/" + file.uuid)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getForm.statusCode());
        String csrf = extractCsrfToken(getForm.body());
        assertNotNull(csrf, "expected masked _csrf token in GET /file/password/{uuid} form");

        for (int i = 1; i <= 10; i++) {
            HttpResponse<String> resp = postForm(client, "/file/password", csrf,
                    "uuid=" + file.uuid + "&password=wrong-" + i);
            assertEquals(302, resp.statusCode(), "attempt " + i + " should reach controller and redirect");
        }

        assertEquals(429, postForm(client, "/file/%70assword", csrf,
                "uuid=" + file.uuid + "&password=wrong-11").statusCode(),
                "percent-encoded /file/%70assword must share the file-password bucket");
    }

    @Test
    void shortLinkResolve_encodedPathAndQrEndpointsShareBucket() throws Exception {
        ensureAdminPasswordSet();
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        for (int i = 1; i <= 10; i++) {
            HttpResponse<Void> resp = client.send(
                    HttpRequest.newBuilder(uri("/s/0000" + i)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, resp.statusCode(), "attempt " + i + " should reach resolver");
        }

        assertEquals(429, client.send(HttpRequest.newBuilder(uri("/%73/00011")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(),
                "percent-encoded /%73/{code} must share the shortlink-resolve bucket");
        assertEquals(429, client.send(HttpRequest.newBuilder(uri("/api/link/00012/qr.svg")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(),
                "/api/link/{code}/qr.svg must share the shortlink-resolve bucket");
        assertEquals(429, client.send(HttpRequest.newBuilder(uri("/api/%6cink/00013/qr.png")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(),
                "percent-encoded /api/%6cink/{code}/qr.png must share the shortlink-resolve bucket");
    }

    @Test
    void shareDownload_encodedPathSharesBucket() throws Exception {
        ensureAdminPasswordSet();
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        for (int i = 1; i <= 10; i++) {
            HttpResponse<Void> resp = client.send(
                    HttpRequest.newBuilder(uri("/api/file/download/wrong" + i)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(302, resp.statusCode(), "attempt " + i + " should reach controller");
        }

        assertEquals(429, client.send(HttpRequest.newBuilder(uri("/api/file/downloa%64/wrong11")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(),
                "percent-encoded /api/file/downloa%64/{token} must share the share-download bucket");
        assertEquals(429, client.send(HttpRequest.newBuilder(uri("/%73hare/wrong12")).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(),
                "percent-encoded /%73hare/{token} must share the share-download bucket");
    }

    @Test
    void shortLinkCreate_encodedPathSharesBucket() throws Exception {
        ensureAdminPasswordSet();
        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        // /admin/password renders a standard form with the XOR-masked _csrf input.
        HttpResponse<String> getForm = client.send(
                HttpRequest.newBuilder(uri("/admin/password")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        String csrf = extractCsrfToken(getForm.body());
        assertNotNull(csrf);

        for (int i = 1; i <= 10; i++) {
            // Private IP fails fast in LinkGuard (400) without external DNS, still counted by RateLimitInterceptor.
            HttpResponse<String> resp = postForm(client, "/api/link", csrf, "url=http://127.0.0.1/test-" + i);
            assertEquals(400, resp.statusCode(), "attempt " + i + " should reach controller");
        }

        assertEquals(429, postForm(client, "/api/%6cink", csrf, "url=http://127.0.0.1/test-11").statusCode(),
                "percent-encoded /api/%6cink must share the shortlink-create bucket");
    }

    private URI uri(String rawPath) {
        return URI.create("http://127.0.0.1:" + port + rawPath);
    }

    private HttpResponse<String> postForm(HttpClient client, String rawPath, String csrf, String formBody) throws Exception {
        String bodyWithCsrf = formBody + "&_csrf=" + URLEncoder.encode(csrf, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(uri(rawPath))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(bodyWithCsrf))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractCsrfToken(String html) {
        Matcher matcher = CSRF_INPUT.matcher(html);
        return matcher.find() ? matcher.group(1) : null;
    }
}
