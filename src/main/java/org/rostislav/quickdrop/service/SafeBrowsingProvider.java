package org.rostislav.quickdrop.service;

import org.rostislav.quickdrop.util.SafeBrowsingUrl;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reputation check against Google Safe Browsing v5's {@code hashes:search} endpoint.
 * Ships disabled; see {@link ApplicationSettingsService#acceptReputationProviderTerms}.
 *
 * <p><strong>Only truncated hash prefixes ever leave this instance — never the URL itself.</strong>
 * Each {@link SafeBrowsingUrl#expressions() expression} of the destination is SHA-256 hashed and only
 * the first 4 bytes of each digest are sent; a match is confirmed locally against the full hashes
 * Google returns. {@code urls:search} (which sends the full URL) is deliberately not used.
 *
 * <p>Not exercised against the live API, which needs a key.
 *
 * <p>Verdicts are cached by canonical URL in a small bounded LRU for the response's
 * {@code cacheDuration}.
 */
@Service
public class SafeBrowsingProvider implements ReputationProvider {
    private static final String API_URL = "https://safebrowsing.googleapis.com/v5/hashes:search";
    private static final int MAX_CACHE_ENTRIES = 10_000;
    private static final long DEFAULT_CACHE_DURATION_MILLIS = Duration.ofMinutes(5).toMillis();
    private static final long MAX_CACHE_DURATION_MILLIS = Duration.ofHours(24).toMillis();
    private static final Set<String> THREAT_TYPES =
            Set.of("MALWARE", "SOCIAL_ENGINEERING", "UNWANTED_SOFTWARE", "POTENTIALLY_HARMFUL_APPLICATION");

    private final ApplicationSettingsService applicationSettingsService;
    private final RestTemplate restTemplate;
    private final Map<String, CachedVerdict> verdictCache = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedVerdict> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            });

    public SafeBrowsingProvider(RestTemplateBuilder restTemplateBuilder, ApplicationSettingsService applicationSettingsService) {
        this.applicationSettingsService = applicationSettingsService;
        this.restTemplate = restTemplateBuilder
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public String id() {
        return "safe_browsing";
    }

    @Override
    public boolean isEnabled() {
        String apiKey = applicationSettingsService.getSafeBrowsingApiKey();
        return applicationSettingsService.isReputationSafeBrowsingEnabled() && apiKey != null && !apiKey.isBlank();
    }

    @Override
    public boolean isMalicious(URI uri) throws ReputationCheckException {
        SafeBrowsingUrl url = SafeBrowsingUrl.canonicalize(uri.toString());
        String cacheKey = url.toString();

        CachedVerdict cached = verdictCache.get(cacheKey);
        if (cached != null && cached.expiresAtEpochMillis > System.currentTimeMillis()) {
            return cached.malicious;
        }

        String apiKey = applicationSettingsService.getSafeBrowsingApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new ReputationCheckException("Safe Browsing API key is not configured");
        }

        List<byte[]> fullHashes = url.expressions().stream().map(SafeBrowsingProvider::sha256).toList();
        List<String> prefixes = fullHashes.stream()
                .map(hash -> Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(hash, 4)))
                .distinct()
                .toList();

        URI requestUri = UriComponentsBuilder.fromUriString(API_URL)
                .queryParam("key", apiKey)
                .queryParam("hashPrefixes", prefixes)
                .build()
                .toUri();

        try {
            ResponseEntity<SafeBrowsingResponse> response = restTemplate.getForEntity(requestUri, SafeBrowsingResponse.class);
            SafeBrowsingResponse body = response.getBody();
            boolean malicious = parseResponse(body, fullHashes);
            long ttl = cacheDurationMillis(body == null ? null : body.cacheDuration);
            verdictCache.put(cacheKey, new CachedVerdict(malicious, System.currentTimeMillis() + ttl));
            return malicious;
        } catch (RestClientException | IllegalArgumentException e) {
            throw new ReputationCheckException("Safe Browsing API call failed: " + e.getMessage(), e);
        }
    }

    /** A returned full hash only counts if it is one of ours and carries a detail to enforce. */
    private static boolean parseResponse(SafeBrowsingResponse body, List<byte[]> ourHashes) {
        if (body == null || body.fullHashes == null) {
            return false;
        }
        for (FullHashEntry entry : body.fullHashes) {
            if (entry.fullHash == null || entry.fullHashDetails == null
                    || entry.fullHashDetails.stream().noneMatch(SafeBrowsingProvider::isEnforceable)) {
                continue;
            }
            byte[] candidate = Base64.getDecoder().decode(entry.fullHash);
            if (ourHashes.stream().anyMatch(ours -> Arrays.equals(candidate, ours))) {
                return true;
            }
        }
        return false;
    }

    // Any attribute rules a detail out: CANARY is not for enforcement, FRAME_ONLY does not apply to a
    // top-level destination, and the API requires unknown values to be disregarded.
    private static boolean isEnforceable(FullHashDetail detail) {
        return detail.threatType != null && THREAT_TYPES.contains(detail.threatType)
                && (detail.attributes == null || detail.attributes.isEmpty());
    }

    /** Parses the API's duration format, e.g. {@code "300s"} or {@code "3.5s"}. */
    private static long cacheDurationMillis(String duration) {
        if (duration != null && duration.endsWith("s")) {
            try {
                double seconds = Double.parseDouble(duration.substring(0, duration.length() - 1));
                if (seconds >= 0) {
                    return Math.min((long) (seconds * 1000), MAX_CACHE_DURATION_MILLIS);
                }
            } catch (NumberFormatException e) {
                return DEFAULT_CACHE_DURATION_MILLIS;
            }
        }
        return DEFAULT_CACHE_DURATION_MILLIS;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed available on every JVM per the platform spec.
            throw new IllegalStateException(e);
        }
    }

    private record CachedVerdict(boolean malicious, long expiresAtEpochMillis) {
    }

    /** Minimal deserialization target for the {@code hashes:search} response body. */
    private static final class SafeBrowsingResponse {
        public List<FullHashEntry> fullHashes;
        public String cacheDuration;
    }

    private static final class FullHashEntry {
        public String fullHash;
        public List<FullHashDetail> fullHashDetails;
    }

    private static final class FullHashDetail {
        public String threatType;
        public List<String> attributes;
    }
}
