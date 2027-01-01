package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostislav.quickdrop.service.AbstractHashFeedProvider.RefreshOutcome;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Exercises the real CSV-parse/hash/tier-1/tier-2 pipeline against known feed content via
 * {@link AbstractHashFeedProvider#loadForTest} -- never hits the live URLhaus feed.
 */
@ExtendWith(MockitoExtension.class)
class UrlhausProviderTest {

    private static final String SAMPLE_ROW =
            "\"12345\",\"2024-01-01 00:00:00\",\"http://evil.example/malware.exe\",\"online\",\"\",\"malware_download\",\"\",\"https://urlhaus.abuse.ch/url/12345/\",\"reporter\"";

    @Mock
    private ApplicationSettingsService applicationSettingsService;

    private UrlhausProvider provider;
    private Path feedFile;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        feedFile = tempDir.resolve("urlhaus.csv");
        provider = new UrlhausProvider(new RestTemplateBuilder(), applicationSettingsService, feedFile);
    }

    private void load(String feedContent) throws IOException {
        provider.loadForTest(feedContent.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void isMaliciousThrowsWhenFeedNeverLoaded() {
        assertThrows(ReputationCheckException.class, () -> provider.isMalicious(URI.create("http://evil.example/malware.exe")));
    }

    @Test
    void blocksAnExactListedUrl() throws Exception {
        load("# comment header\n" + SAMPLE_ROW + "\n");
        assertTrue(provider.isMalicious(URI.create("http://evil.example/malware.exe")));
    }

    @Test
    void allowsADifferentPathOnTheSameHost() throws Exception {
        // Deliberately not host matching: URLhaus entries frequently sit on compromised legitimate hosts.
        load(SAMPLE_ROW + "\n");
        assertFalse(provider.isMalicious(URI.create("http://evil.example/some-other-page")));
    }

    @Test
    void matchIsCaseInsensitiveAndIgnoresATrailingSlash() throws Exception {
        load(SAMPLE_ROW + "\n");
        assertTrue(provider.isMalicious(URI.create("HTTP://EVIL.EXAMPLE/malware.exe")));
        assertTrue(provider.isMalicious(URI.create("http://evil.example/malware.exe/")));
    }

    @Test
    void skipsCommentAndMalformedLines() throws Exception {
        load("# id,dateadded,url,...\nnot,enough,columns\n" + SAMPLE_ROW + "\n");
        assertTrue(provider.isMalicious(URI.create("http://evil.example/malware.exe")));
    }

    @Test
    void isEnabledRequiresBothTheFlagAndAnAuthKey() {
        when(applicationSettingsService.isReputationUrlhausEnabled()).thenReturn(true);
        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("");
        assertFalse(provider.isEnabled(), "blank auth key must disable the provider even if the flag is on");

        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("real-key");
        assertTrue(provider.isEnabled());
    }

    @Test
    void id() {
        assertEquals("urlhaus", provider.id());
    }

    @Test
    void requestUrlEmbedsTrimmedEncodedAuthKeyAndKeepsFeedUrlRedacted() {
        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("  secret/key+1  ");

        assertEquals("https://urlhaus-api.abuse.ch/v2/files/exports/secret%2Fkey+1/online.csv", provider.requestUrl());
        assertEquals("https://urlhaus-api.abuse.ch/v2/files/exports/<AUTH-KEY>/online.csv", provider.feedUrl());
        assertFalse(provider.feedUrl().contains("secret"));
    }

    @Test
    void refreshFetchesV2OnlineCsvExportAndLoadsEntries() throws Exception {
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        RestTemplateBuilder builder = new RestTemplateBuilder()
                .additionalCustomizers(rt -> serverRef.set(MockRestServiceServer.bindTo(rt).build()));
        UrlhausProvider mockBackedProvider = new UrlhausProvider(builder, applicationSettingsService, feedFile);

        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("my-auth-key");
        serverRef.get().expect(requestTo("https://urlhaus-api.abuse.ch/v2/files/exports/my-auth-key/online.csv"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("# header\n" + SAMPLE_ROW + "\n", MediaType.TEXT_PLAIN));

        RefreshOutcome outcome = mockBackedProvider.refresh();

        serverRef.get().verify();
        assertEquals(RefreshOutcome.Status.UPDATED, outcome.status());
        assertEquals(1, outcome.entryCount());
        assertTrue(mockBackedProvider.isLoaded());
        assertTrue(mockBackedProvider.isMalicious(URI.create("http://evil.example/malware.exe")));
    }

    @Test
    void refreshSkipsWithoutConsumingRateLimitWhenAuthKeyIsBlank() throws Exception {
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        RestTemplateBuilder builder = new RestTemplateBuilder()
                .additionalCustomizers(rt -> serverRef.set(MockRestServiceServer.bindTo(rt).build()));
        UrlhausProvider mockBackedProvider = new UrlhausProvider(builder, applicationSettingsService, feedFile);

        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("   ");
        assertEquals(RefreshOutcome.Status.SKIPPED, mockBackedProvider.refresh().status());
        assertFalse(mockBackedProvider.isLoaded());

        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn("fresh-key");
        serverRef.get().expect(requestTo("https://urlhaus-api.abuse.ch/v2/files/exports/fresh-key/online.csv"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(SAMPLE_ROW + "\n", MediaType.TEXT_PLAIN));

        RefreshOutcome outcome = mockBackedProvider.refresh();
        serverRef.get().verify();
        assertEquals(RefreshOutcome.Status.UPDATED, outcome.status());
        assertTrue(mockBackedProvider.isLoaded());
    }

    @Test
    void refreshRedactsAuthKeyFromNetworkErrorMessages() {
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        RestTemplateBuilder builder = new RestTemplateBuilder()
                .additionalCustomizers(rt -> serverRef.set(MockRestServiceServer.bindTo(rt).build()));
        UrlhausProvider mockBackedProvider = new UrlhausProvider(builder, applicationSettingsService, feedFile);

        String secretKey = "super-secret-urlhaus-key";
        when(applicationSettingsService.getUrlhausAuthKey()).thenReturn(secretKey);
        serverRef.get().expect(requestTo("https://urlhaus-api.abuse.ch/v2/files/exports/" + secretKey + "/online.csv"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withException(new IOException("connection refused")));

        RefreshOutcome outcome = mockBackedProvider.refresh();

        serverRef.get().verify();
        assertEquals(RefreshOutcome.Status.FAILED, outcome.status());
        assertNotNull(outcome.failureReason());
        assertFalse(outcome.failureReason().contains(secretKey),
                "failure reason must never expose the Auth-Key: " + outcome.failureReason());
        assertTrue(outcome.failureReason().contains("<AUTH-KEY>"),
                "failure reason should keep the redacted URL for debugging: " + outcome.failureReason());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://evil.example:443/files/malware.exe",
            "https://evil.example./files/malware.exe",
            "https://evil.example/files/malware.exe?x",
            "https://evil.example/files/malware.exe?x=1&y=2",
            "https://evil.example/files/%6Dalware.exe",
            "https://evil.example/%66iles/malware%2Eexe",
            "https://evil.example/files/malware.exe#top",
            "https://evil.example/files/./malware.exe",
            "https://evil.example/a/../files/malware.exe",
            "https://evil.example/a/%2e%2E/files/malware.exe",
    })
    void variantsOfAListedUrlAreBlocked(String variant) throws Exception {
        load(row("https://evil.example/files/malware.exe"));
        assertTrue(provider.isMalicious(URI.create(variant)), variant);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://evil.example/files/malware.exe",
            "http://evil.example:80/files/malware.exe",
    })
    void aFeedEntryInNonCanonicalFormStillMatches(String candidate) throws Exception {
        load(row("http://EVIL.example.:80/files/%6Dalware.exe#x"));
        assertTrue(provider.isMalicious(URI.create(candidate)), candidate);
    }

    @Test
    void aNonDefaultPortStaysSignificant() throws Exception {
        load(row("https://evil.example/malware.exe"));
        assertFalse(provider.isMalicious(URI.create("https://evil.example:8443/malware.exe")));
        assertFalse(provider.isMalicious(URI.create("https://evil.example:80/malware.exe")));
    }

    @Test
    void anEntryListedWithAQueryDoesNotBlockOtherQueries() throws Exception {
        load(row("https://evil.example/index.php?id=5"));
        assertTrue(provider.isMalicious(URI.create("https://evil.example:443/index.php?id=%35")));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/index.php")));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/index.php?id=6")));
    }

    @Test
    void anEscapedDelimiterIsNotTreatedAsTheDelimiterItself() throws Exception {
        load(row("https://evil.example/a/b"));
        assertFalse(provider.isMalicious(URI.create("https://evil.example/a%2Fb")));
    }

    private static String row(String url) {
        return "\"1\",\"2024-01-01 00:00:00\",\"" + url + "\",\"online\"\n";
    }
}
