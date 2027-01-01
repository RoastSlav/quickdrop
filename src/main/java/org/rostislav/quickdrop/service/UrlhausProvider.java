package org.rostislav.quickdrop.service;

import org.rostislav.quickdrop.util.Fnv1aHash;
import org.rostislav.quickdrop.util.UrlCanonicalizer;
import org.rostislav.quickdrop.util.AppPaths;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * URL-blocklist reputation check backed by <a href="https://urlhaus.abuse.ch/">URLhaus</a>
 * (abuse.ch)'s "online" CSV export ({@code urlhaus-api.abuse.ch/v2/files/exports/<AUTH-KEY>/online.csv})
 * — currently-active malware-distribution URLs, refreshed every 5 minutes. Requires a free Auth-Key
 * from {@code auth.abuse.ch}; fair-use, non-commercial licence. Ships disabled; see
 * {@link ApplicationSettingsService#acceptReputationProviderTerms}.
 *
 * <p><strong>Exact URL match only, deliberately not host match.</strong> Both sides are compared in
 * {@link UrlCanonicalizer#url} form, and an entry without a query also matches the URL with one.
 * URLhaus entries frequently sit on legitimate-but-compromised hosts (a hacked WordPress site serving malware
 * from one path, say) — matching by host would block every other, innocent page on that same
 * domain. Matching the exact reported URL avoids that false-positive class at the cost of
 * missing other malicious paths on the same compromised host, which is the right trade-off for
 * a check that runs automatically against user-submitted links.
 */
@Service
public class UrlhausProvider extends AbstractHashFeedProvider implements ReputationProvider {
    private static final String EXPORT_URL_PREFIX = "https://urlhaus-api.abuse.ch/v2/files/exports/";
    private static final String EXPORT_FILE_NAME = "/online.csv";
    private static final String REDACTED_KEY_PLACEHOLDER = "<AUTH-KEY>";
    private static final String LOG_FEED_URL = EXPORT_URL_PREFIX + REDACTED_KEY_PLACEHOLDER + EXPORT_FILE_NAME;
    // abuse.ch's documented floor for automated polling of this feed.
    private static final long MIN_SYNC_INTERVAL_MILLIS = 5L * 60 * 1000;

    private final ApplicationSettingsService applicationSettingsService;

    @Autowired
    public UrlhausProvider(RestTemplateBuilder restTemplateBuilder, ApplicationSettingsService applicationSettingsService) {
        this(restTemplateBuilder, applicationSettingsService, AppPaths.REPUTATION_FEEDS.resolve("urlhaus.csv"));
    }

    /** Lets tests redirect the on-disk feed file to a {@code @TempDir}. */
    UrlhausProvider(RestTemplateBuilder restTemplateBuilder, ApplicationSettingsService applicationSettingsService, Path rawFeedFile) {
        super(restTemplateBuilder, rawFeedFile);
        this.applicationSettingsService = applicationSettingsService;
    }

    @Override
    public String id() {
        return "urlhaus";
    }

    @Override
    public boolean isEnabled() {
        String authKey = applicationSettingsService.getUrlhausAuthKey();
        return applicationSettingsService.isReputationUrlhausEnabled() && authKey != null && !authKey.isBlank();
    }

    @Override
    protected String feedUrl() {
        return LOG_FEED_URL;
    }

    @Override
    protected String requestUrl() {
        String authKey = applicationSettingsService.getUrlhausAuthKey();
        if (authKey == null || authKey.isBlank()) {
            return null;
        }
        String encodedKey = UriUtils.encodePathSegment(authKey.trim(), StandardCharsets.UTF_8);
        return EXPORT_URL_PREFIX + encodedKey + EXPORT_FILE_NAME;
    }

    @Override
    protected String redactForLog(String message) {
        if (message == null) {
            return null;
        }
        String authKey = applicationSettingsService.getUrlhausAuthKey();
        if (authKey == null || authKey.isBlank()) {
            return message;
        }
        String trimmed = authKey.trim();
        String encoded = UriUtils.encodePathSegment(trimmed, StandardCharsets.UTF_8);
        return message.replace(encoded, REDACTED_KEY_PLACEHOLDER).replace(trimmed, REDACTED_KEY_PLACEHOLDER);
    }

    @Override
    protected long minSyncIntervalMillis() {
        return MIN_SYNC_INTERVAL_MILLIS;
    }

    @Override
    protected String normalizeLine(String rawLine) {
        String trimmed = rawLine.strip();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) {
            return null;
        }
        String url = extractUrlColumn(trimmed);
        return url == null ? null : UrlCanonicalizer.url(url);
    }

    /**
     * Pulls the {@code url} field (3rd column) out of one quoted-CSV row. URLhaus's own values
     * never contain embedded commas or quotes (they're already-escaped URLs), so a plain split
     * on {@code ","} between quoted fields is sufficient — no general CSV-quoting edge cases
     * to handle here.
     */
    private static String extractUrlColumn(String csvLine) {
        String[] fields = csvLine.split("\",\"");
        if (fields.length < 3) {
            return null;
        }
        String url = fields[2];
        if (url.startsWith("\"")) {
            url = url.substring(1);
        }
        if (url.endsWith("\"")) {
            url = url.substring(0, url.length() - 1);
        }
        return url.isBlank() ? null : url;
    }

    @Override
    public boolean isMalicious(URI uri) throws ReputationCheckException {
        if (!isLoaded()) {
            throw new ReputationCheckException("URLhaus feed has not loaded yet");
        }
        String candidate = UrlCanonicalizer.url(uri.toString());
        int query = candidate.indexOf('?');
        // An entry listed without a query covers the same URL with any query added.
        return isListed(candidate) || (query >= 0 && isListed(candidate.substring(0, query)));
    }

    private boolean isListed(String candidate) {
        return tier1Contains(Fnv1aHash.hash64(candidate)) && tier2Confirm(candidate);
    }
}
