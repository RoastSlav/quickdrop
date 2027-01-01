package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.CookieManager;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Runs on a real connector: form size limits belong to Tomcat, which MockMvc bypasses. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PasteFormSizeTest extends QuickdropIntegrationTest {

    private static final String URLENCODED = "application/x-www-form-urlencoded";
    private static final Pattern PASTE_LOCATION = Pattern.compile(".*/file/([0-9a-f-]{36}).*");

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationSettingsService applicationSettingsService;

    private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    private String csrf;

    @BeforeEach
    void openForm() throws Exception {
        if (!applicationSettingsService.isAdminPasswordSet()) {
            applicationSettingsService.setAdminPassword("admin-test-pw-1234");
        }
        String page = client.send(HttpRequest.newBuilder(uri("/file/paste/new")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        Matcher token = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(page);
        assertTrue(token.find(), "the form must carry a CSRF token");
        csrf = token.group(1);
    }

    @Test
    void pasteNearTheSizeLimitIsAcceptedAndStoredUnchanged() throws Exception {
        // 9 MB of UTF-8, which URL encoding triples on the wire.
        String content = "a+b & c=100% \r\n" + "é".repeat(9 * 1024 * 1024 / 2);

        String uuid = createdUuid(post("/file/paste", form("title=big&syntax=text&content=" + encode(content)), false));

        assertEquals(content, Files.readString(storageDir.resolve(uuid)));
    }

    @Test
    void largePasteWithoutContentLengthIsAccepted() throws Exception {
        String content = "é".repeat(1024 * 1024);

        String uuid = createdUuid(post("/file/paste", form("title=big&syntax=text&content=" + encode(content)), true));

        assertEquals(content, Files.readString(storageDir.resolve(uuid)));
    }

    @Test
    void largeEditIsAccepted() throws Exception {
        String uuid = createdUuid(post("/file/paste",
                form("title=big&syntax=text&content=small&password=pw&editOnly=true"), false));
        post("/file/password", form("uuid=" + uuid + "&password=pw"), false);
        String content = "é".repeat(1024 * 1024);

        HttpResponse<Void> response = post("/file/paste/edit/" + uuid,
                form("title=big&syntax=text&version=0&content=" + encode(content)), false);

        assertEquals(uuid, createdUuid(response));
        assertEquals(content, Files.readString(storageDir.resolve(uuid)));
    }

    @Test
    void pasteBeyondTheLimitIsRefused() throws Exception {
        String oversized = form("content=" + "a".repeat(32 * 1024 * 1024));

        assertEquals(413, post("/file/paste", oversized, true).statusCode());
        assertEquals("HTTP/1.1 413", statusForDeclaredLength("/file/paste", 40 * 1024 * 1024));
    }

    @Test
    void largeFormPostElsewhereIsRefused() throws Exception {
        String large = form("uuid=x&password=" + "a".repeat(3 * 1024 * 1024));

        for (String path : new String[]{"/file/password", "/admin/password", "/file/paste/new"}) {
            assertEquals(413, post(path, large, false).statusCode(), path);
            assertEquals(413, post(path, large, true).statusCode(), path + " without Content-Length");
        }
    }

    @Test
    void multipartLimitsAreUnchanged() throws Exception {
        String large = "a".repeat(3 * 1024 * 1024);

        assertEquals(413, postMultipart("/file/password", part("password", null, large)).statusCode());

        HttpResponse<Void> upload = postMultipart("/api/file/upload-chunk",
                part("fileName", null, "big.bin")
                        + part("chunkNumber", null, "0")
                        + part("totalChunks", null, "2")
                        + part("uploadId", null, "size-limit-test")
                        + part("file", "big.bin", large));
        assertEquals(200, upload.statusCode());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String form(String fields) {
        return "_csrf=" + encode(csrf) + "&" + fields;
    }

    private HttpResponse<Void> post(String path, String body, boolean chunked) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpRequest.BodyPublisher publisher = chunked
                ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))
                : HttpRequest.BodyPublishers.ofByteArray(bytes);
        return send(path, URLENCODED, publisher);
    }

    private HttpResponse<Void> postMultipart(String path, String parts) throws Exception {
        String body = part("_csrf", null, csrf) + parts + "--boundary--\r\n";
        return send(path, "multipart/form-data; boundary=boundary", HttpRequest.BodyPublishers.ofString(body));
    }

    private static String part(String name, String fileName, String value) {
        return "--boundary\r\nContent-Disposition: form-data; name=\"" + name + "\""
                + (fileName == null ? "" : "; filename=\"" + fileName + "\"")
                + "\r\n\r\n" + value + "\r\n";
    }

    private HttpResponse<Void> send(String path, String contentType, HttpRequest.BodyPublisher body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", contentType)
                        .POST(body)
                        .build(),
                HttpResponse.BodyHandlers.discarding());
    }

    /** Sends only the headers, so the refusal is read without racing an unread body. */
    private String statusForDeclaredLength(String path, long length) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: " + URLENCODED + "\r\nContent-Length: " + length + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
        }
    }

    private static String createdUuid(HttpResponse<Void> response) {
        assertEquals(302, response.statusCode());
        Matcher location = PASTE_LOCATION.matcher(response.headers().firstValue("Location").orElse(""));
        assertTrue(location.matches(), "expected a redirect to the paste");
        return location.group(1);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
