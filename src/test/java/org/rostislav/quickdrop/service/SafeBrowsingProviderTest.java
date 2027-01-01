package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Runs against a stubbed {@code hashes:search} endpoint; nothing is ever sent to Google. */
@ExtendWith(MockitoExtension.class)
class SafeBrowsingProviderTest {

    @Mock
    private ApplicationSettingsService applicationSettingsService;

    private SafeBrowsingProvider provider;
    private MockRestServiceServer server;
    private final List<URI> requests = new ArrayList<>();

    @BeforeEach
    void setUp() {
        lenient().when(applicationSettingsService.getSafeBrowsingApiKey()).thenReturn("test-key");
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        RestTemplateBuilder builder = new RestTemplateBuilder()
                .additionalCustomizers(rt -> serverRef.set(MockRestServiceServer.bindTo(rt).build()));
        provider = new SafeBrowsingProvider(builder, applicationSettingsService);
        server = serverRef.get();
    }

    private void respond(ExpectedCount count, String json) {
        server.expect(count, request -> requests.add(request.getURI()))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    private static byte[] sha256(String expression) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(expression.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String match(String expression, String details, String cacheDuration) {
        return "{\"fullHashes\":[{\"fullHash\":\"" + Base64.getEncoder().encodeToString(sha256(expression))
                + "\",\"fullHashDetails\":" + details + "}],\"cacheDuration\":\"" + cacheDuration + "\"}";
    }

    private static final String MALWARE = "[{\"threatType\":\"MALWARE\"}]";

    @Test
    void flagsAUrlUnderAListedHostSuffix() throws Exception {
        respond(ExpectedCount.once(), match("evil.example/", MALWARE, "300s"));
        assertTrue(provider.isMalicious(URI.create("https://login.evil.example:8443/a/b.html?q=1#f")));
    }

    @Test
    void flagsAListedPathPrefix() throws Exception {
        respond(ExpectedCount.once(), match("evil.example/a/", MALWARE, "300s"));
        assertTrue(provider.isMalicious(URI.create("http://EVIL.example./a/b.html")));
    }

    @Test
    void sendsOneFourBytePrefixPerExpression() throws Exception {
        respond(ExpectedCount.once(), "{\"cacheDuration\":\"300s\"}");

        assertFalse(provider.isMalicious(URI.create("http://a.b.com/1/2.html?param=1")));

        Set<String> expected = Stream.of("a.b.com/1/2.html?param=1", "a.b.com/1/2.html", "a.b.com/", "a.b.com/1/",
                        "b.com/1/2.html?param=1", "b.com/1/2.html", "b.com/", "b.com/1/")
                .map(e -> Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(sha256(e), 4)))
                .collect(Collectors.toSet());
        var query = UriComponentsBuilder.fromUri(requests.getFirst()).build().getQueryParams();
        assertEquals(expected, Set.copyOf(query.get("hashPrefixes")));
        assertEquals(List.of("test-key"), query.get("key"));
    }

    @Test
    void aFullHashThatIsNotOursIsNotAMatch() throws Exception {
        respond(ExpectedCount.once(), match("other.example/", MALWARE, "300s"));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/")));
    }

    @Test
    void detailsThatMustNotBeEnforcedAreIgnored() throws Exception {
        respond(ExpectedCount.once(), match("evil.example/", "["
                + "{\"threatType\":\"MALWARE\",\"attributes\":[\"CANARY\"]},"
                + "{\"threatType\":\"MALWARE\",\"attributes\":[\"FRAME_ONLY\"]},"
                + "{\"threatType\":\"MALWARE\",\"attributes\":[\"SOMETHING_NEW\"]},"
                + "{\"threatType\":\"SOMETHING_NEW\"},"
                + "{\"threatType\":\"THREAT_TYPE_UNSPECIFIED\"}]", "300s"));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/")));
    }

    @Test
    void anEnforceableDetailCountsNextToAnIgnoredOne() throws Exception {
        respond(ExpectedCount.once(), match("evil.example/",
                "[{\"threatType\":\"SOMETHING_NEW\"},{\"threatType\":\"SOCIAL_ENGINEERING\"}]", "300s"));
        assertTrue(provider.isMalicious(URI.create("https://evil.example/")));
    }

    @Test
    void aVerdictIsReusedForTheCacheDuration() throws Exception {
        respond(ExpectedCount.once(), match("evil.example/", MALWARE, "300s"));
        assertTrue(provider.isMalicious(URI.create("https://evil.example/")));
        assertTrue(provider.isMalicious(URI.create("https://evil.example/")));
        server.verify();
    }

    @Test
    void anExpiredVerdictIsLookedUpAgain() throws Exception {
        respond(ExpectedCount.twice(), "{\"cacheDuration\":\"0s\"}");
        assertFalse(provider.isMalicious(URI.create("https://evil.example/")));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/")));
        server.verify();
    }

    @Test
    void anApiErrorIsReportedAsAFailedCheck() {
        server.expect(request -> {
        }).andRespond(withServerError());
        assertThrows(ReputationCheckException.class, () -> provider.isMalicious(URI.create("https://evil.example/")));
    }
}
