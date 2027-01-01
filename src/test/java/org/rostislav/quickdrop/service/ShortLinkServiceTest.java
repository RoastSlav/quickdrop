package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.ShortLink;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.repository.FileRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link ShortLinkService}'s redirect-link creation and resolution,
 * against the real Spring context so {@link LinkGuard} and {@link ShortCodeService} run
 * unmocked.
 */
class ShortLinkServiceTest extends QuickdropIntegrationTest {

    @Autowired
    private ShortLinkService shortLinkService;
    @Autowired
    private ShortLinkRepository shortLinkRepository;
    @Autowired
    private FileRepository fileRepository;

    @Test
    void createUploadLinkReusesOneOfSeveralUnlimitedLinks() {
        StoredFile file = new StoredFile();
        file.uuid = UUID.randomUUID().toString();
        file.name = "twice.txt";
        file.size = 1;
        fileRepository.save(file);
        shortLinkRepository.save(new UploadShareLink("twinA001", file, null, null));
        shortLinkRepository.save(new UploadShareLink("twinB001", file, null, null));

        UploadShareLink link = shortLinkService.createUploadLink(file.uuid, null, null);

        assertEquals("twinA001", link.code);
        assertEquals(2, shortLinkRepository.findAllByFile(file).size());
    }

    @Test
    void createRedirectLinkPersistsNormalizedAbsoluteUrl() {
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/page", null, null, null, false, "127.0.0.1");

        assertEquals("https://example.com/page", link.targetUrl);
        assertNotNull(link.code);
        assertTrue(shortLinkRepository.existsByShareToken(link.code));
    }

    @Test
    void createRedirectLinkRejectsUnsafeDestination() {
        LinkRejectedException ex = assertThrows(LinkRejectedException.class,
                () -> shortLinkService.createRedirectLink("http://127.0.0.1/admin", null, null, null, false, "127.0.0.1"));
        assertEquals("unsafe_destination", ex.getReasonCode());
    }

    @Test
    void createRedirectLinkRejectsInvalidInput() {
        LinkRejectedException ex = assertThrows(LinkRejectedException.class,
                () -> shortLinkService.createRedirectLink("   ", null, null, null, false, "127.0.0.1"));
        assertEquals("invalid_url", ex.getReasonCode());
    }

    @Test
    void createRedirectLinkHonorsCustomAlias() {
        String alias = "my-custom-" + UUID.randomUUID().toString().substring(0, 8);
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com", null, null, alias, true, "127.0.0.1");
        assertEquals(alias, link.code);
        assertTrue(link.createdByAdmin);
    }

    @Test
    void createRedirectLinkRejectsReservedAlias() {
        // createdByAdmin=true: the admin gate and reserved-word check share the "invalid_alias" code, so passing false would pass for the wrong reason.
        LinkRejectedException ex = assertThrows(LinkRejectedException.class,
                () -> shortLinkService.createRedirectLink("example.com", null, null, "admin", true, "127.0.0.1"));
        assertEquals("invalid_alias", ex.getReasonCode());
    }

    @Test
    void createRedirectLinkRejectsDuplicateAlias() {
        String alias = "dup-" + UUID.randomUUID().toString().substring(0, 8);
        shortLinkService.createRedirectLink("example.com/a", null, null, alias, true, "127.0.0.1");
        LinkRejectedException ex = assertThrows(LinkRejectedException.class,
                () -> shortLinkService.createRedirectLink("example.com/b", null, null, alias, true, "127.0.0.1"));
        assertEquals("invalid_alias", ex.getReasonCode());
    }

    @Test
    void createRedirectLinkRejectsCustomAliasForNonAdminByDefault() {
        String alias = "nonadmin-" + UUID.randomUUID().toString().substring(0, 8);
        LinkRejectedException ex = assertThrows(LinkRejectedException.class,
                () -> shortLinkService.createRedirectLink("example.com", null, null, alias, false, "127.0.0.1"));
        assertEquals("invalid_alias", ex.getReasonCode());
    }

    @Test
    void resolveAndRecordVisitReturnsEmptyForUnknownCode() {
        assertTrue(shortLinkService.resolveAndRecordVisit("no-such-code").isEmpty());
    }

    @Test
    void resolveAndRecordVisitReturnsEmptyForExpiredLink() {
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/expired", LocalDate.now().minusDays(1), null, null, false, "127.0.0.1");
        assertTrue(shortLinkService.resolveAndRecordVisit(link.code).isEmpty());
    }

    @Test
    void resolveAndRecordVisitIncrementsUseCountAndDecrementsRemainingUses() {
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/limited", null, 2, null, false, "127.0.0.1");

        Optional<ShortLink> first = shortLinkService.resolveAndRecordVisit(link.code);
        assertTrue(first.isPresent());
        assertEquals(1, first.get().useCount);
        assertEquals(1, first.get().remainingUses);

        Optional<ShortLink> second = shortLinkService.resolveAndRecordVisit(link.code);
        assertTrue(second.isPresent());
        assertEquals(2, second.get().useCount);
        assertEquals(0, second.get().remainingUses);
    }

    @Test
    void resolveAndRecordVisitReturnsEmptyOnceExhausted() {
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/one-use", null, 1, null, false, "127.0.0.1");

        assertTrue(shortLinkService.resolveAndRecordVisit(link.code).isPresent());
        assertTrue(shortLinkService.resolveAndRecordVisit(link.code).isEmpty(),
                "a second visit to a one-use link must be rejected");
    }

    @Test
    void resolveAndRecordVisitDoesNotDecrementUnlimitedLink() {
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/unlimited", null, null, null, false, "127.0.0.1");

        Optional<ShortLink> visited = shortLinkService.resolveAndRecordVisit(link.code);
        assertTrue(visited.isPresent());
        assertNull(visited.get().remainingUses);
        assertEquals(1, visited.get().useCount);
    }

    @Test
    void resolveAndRecordVisitDoesNotConsumeUploadShareLinkUses() {
        StoredFile file = new StoredFile();
        file.uuid = UUID.randomUUID().toString();
        file.name = "doc.txt";
        file.size = 5;
        file.uploadDate = LocalDate.now();
        fileRepository.save(file);

        UploadShareLink uploadLink = shortLinkService.createUploadLink(file.uuid, null, 1);

        Optional<ShortLink> resolved = shortLinkService.resolveAndRecordVisit(uploadLink.code);
        assertTrue(resolved.isPresent());
        UploadShareLink reloaded = shortLinkRepository.findUploadLinkById(uploadLink.getId()).orElseThrow();
        assertEquals(1, reloaded.remainingUses, "upload share links must only be consumed on download");
        assertEquals(0, reloaded.useCount);
    }

    @Test
    void resolveAndRecordVisitConcurrentOneUseLinkClaimsAtMostOnce() throws Exception {
        // Public IP literal avoids external DNS lookups in LinkGuard so all threads race on the DB claim.
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/single-use", null, 1, null, false, "127.0.0.1");

        long successes = raceVisits(link.code, 12);

        assertEquals(1, successes, "a single-use redirect link must never be redeemed more than once");
        RedirectLink reloaded = shortLinkRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(0, reloaded.remainingUses);
        assertEquals(1, reloaded.useCount);
    }

    @Test
    void resolveAndRecordVisitConcurrentMultiUseLinkRespectsLimit() throws Exception {
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/three-uses", null, 3, null, false, "127.0.0.1");

        long successes = raceVisits(link.code, 12);

        assertEquals(3, successes, "a 3-use redirect link must succeed exactly 3 times under concurrency");
        RedirectLink reloaded = shortLinkRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(0, reloaded.remainingUses);
        assertEquals(3, reloaded.useCount);
    }

    private long raceVisits(String code, int concurrency) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    return shortLinkService.resolveAndRecordVisit(code, "127.0.0.1", "test").isPresent();
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            long successes = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(15, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            return successes;
        } finally {
            executor.shutdownNow();
        }
    }
}
