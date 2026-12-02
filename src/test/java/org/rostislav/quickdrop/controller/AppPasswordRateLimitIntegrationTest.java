package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Full-stack (embedded Tomcat) tests verifying that {@code POST /password/login} is
 * rate-limited across both plain and percent-encoded paths while {@code GET /password/login}
 * does not consume the budget.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AppPasswordRateLimitIntegrationTest extends ControllerTestSupport {

    private static final Pattern CSRF_INPUT = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");

    @LocalServerPort
    private int port;

    @Test
    void appPasswordLogin_rateLimitedAcrossPlainAndEncodedPaths_getDoesNotCount() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> {
            s.setAppPasswordEnabled(true);
            s.setAppPasswordHash(passwordEncoder.encode("correct-app-password"));
        });

        HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        // Repeated GETs to render the login form must not consume POST attempts.
        String csrf = null;
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> getForm = client.send(
                    HttpRequest.newBuilder(uri("/password/login")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, getForm.statusCode());
            csrf = extractCsrfToken(getForm.body());
        }
        assertNotNull(csrf, "expected masked _csrf token in GET /password/login form");

        for (int i = 1; i <= 10; i++) {
            HttpResponse<String> resp = postLogin(client, "/password/login", csrf, "wrong-" + i);
            assertEquals(302, resp.statusCode(), "attempt " + i + " should reach authentication filter");
        }

        HttpResponse<String> eleventh = postLogin(client, "/password/login", csrf, "wrong-11");
        assertEquals(429, eleventh.statusCode());
        assertEquals("60", eleventh.headers().firstValue("Retry-After").orElse(null));

        HttpResponse<String> encodedLogin = postLogin(client, "/password/%6cogin", csrf, "wrong-12");
        assertEquals(429, encodedLogin.statusCode(),
                "percent-encoded /password/%6cogin must share the app-password rate-limit bucket");

        HttpResponse<String> encodedPassword = postLogin(client, "/%70assword/login", csrf, "wrong-13");
        assertEquals(429, encodedPassword.statusCode(),
                "percent-encoded /%70assword/login must share the app-password rate-limit bucket");
    }

    private URI uri(String rawPath) {
        return URI.create("http://127.0.0.1:" + port + rawPath);
    }

    private HttpResponse<String> postLogin(HttpClient client, String rawPath, String csrf, String password) throws Exception {
        String body = "username=appUser&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8)
                + "&_csrf=" + URLEncoder.encode(csrf, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(uri(rawPath))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String extractCsrfToken(String html) {
        Matcher matcher = CSRF_INPUT.matcher(html);
        return matcher.find() ? matcher.group(1) : null;
    }
}
