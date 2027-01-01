package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.ApplicationSettingsEntity;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.repository.ApplicationSettingsRepository;
import org.rostislav.quickdrop.repository.FileRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.StorageBackend;
import org.rostislav.quickdrop.storage.StorageService;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;

import java.io.IOException;
import java.time.LocalDateTime;

import java.time.LocalDate;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests {@link ScheduleService}'s cleanup jobs (invoked directly rather than waiting
 * on their {@code @Scheduled} cron triggers) against the real Spring context.
 */
class ScheduleServiceTest extends QuickdropIntegrationTest {

    @Autowired
    private ScheduleService scheduleService;
    @Autowired
    private FileRepository fileRepository;
    @Autowired
    private UploadRepository uploadRepository;
    @Autowired
    private ShortLinkRepository shareTokenRepository;
    @Autowired
    private StorageService storageService;

    @Autowired
    private ApplicationSettingsRepository applicationSettingsRepository;
    @Autowired
    private CacheManager cacheManager;

    /** The orphan scan looks at every live row, so rows left by other tests would skew it. */
    @BeforeEach
    void retireEarlierRows() {
        uploadRepository.findAll().forEach(upload -> {
            upload.deleted = true;
            uploadRepository.save(upload);
        });
    }

    @AfterEach
    void restoreLocalBackend() {
        updateSettings(settings -> settings.setStorageBackend(StorageBackend.LOCAL));
    }

    private void updateSettings(Consumer<ApplicationSettingsEntity> change) {
        ApplicationSettingsEntity settings = applicationSettingsRepository.findById(1L).orElseThrow();
        change.accept(settings);
        applicationSettingsRepository.save(settings);
        cacheManager.getCache("applicationSettings").clear();
    }

    private StoredFile persistStoredFile() throws IOException {
        StoredFile file = persistFile(LocalDate.now(), false);
        try (var out = storageService.getOutputStream(file.uuid)) {
            out.write("real content".getBytes());
        }
        return file;
    }

    private boolean isDeleted(StoredFile file) {
        return uploadRepository.findByUUID(file.uuid).orElseThrow().deleted;
    }

    private StoredFile persistFile(LocalDate uploadDate, boolean keepIndefinitely) {
        StoredFile file = new StoredFile();
        file.uuid = UUID.randomUUID().toString();
        file.name = "f-" + file.uuid + ".txt";
        file.size = 5;
        file.keepIndefinitely = keepIndefinitely;
        StoredFile saved = fileRepository.save(file);
        // @PrePersist stamps uploadDate = today on insert; overwrite it directly for the test.
        saved.uploadDate = uploadDate;
        return fileRepository.save(saved);
    }

    @Test
    void deleteOldFilesRemovesExpiredNonPinnedFiles() {
        StoredFile expired = persistFile(LocalDate.now().minusDays(40), false);

        scheduleService.deleteOldFiles(30);

        assertTrue(uploadRepository.findByUUID(expired.uuid).orElseThrow().deleted);
    }

    @Test
    void deleteOldFilesLeavesKeepIndefinitelyFilesAlone() {
        StoredFile pinned = persistFile(LocalDate.now().minusDays(40), true);

        scheduleService.deleteOldFiles(30);

        assertFalse(uploadRepository.findByUUID(pinned.uuid).orElseThrow().deleted,
                "keepIndefinitely files must be immune to the age-based cleanup");
    }

    @Test
    void deleteOldFilesLeavesRecentFilesAlone() {
        StoredFile recent = persistFile(LocalDate.now(), false);

        scheduleService.deleteOldFiles(30);

        assertFalse(uploadRepository.findByUUID(recent.uuid).orElseThrow().deleted);
    }

    @Test
    void deleteOldFilesIsANoOpWhenNothingIsEligible() {
        persistFile(LocalDate.now(), false);
        assertDoesNotThrow(() -> scheduleService.deleteOldFiles(30));
    }

    @Test
    void cleanDatabaseFromDeletedFilesSoftDeletesOrphanedRows() throws Exception {
        StoredFile orphan = persistFile(LocalDate.now(), false);
        assertFalse(storageService.exists(orphan.uuid), "precondition: no physical file was written for this uuid");

        StoredFile healthy = persistFile(LocalDate.now(), false);
        try (var out = storageService.getOutputStream(healthy.uuid)) {
            out.write("real content".getBytes());
        }

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertTrue(uploadRepository.findByUUID(orphan.uuid).orElseThrow().deleted,
                "a DB row whose physical file is missing must be soft-deleted by the orphan scan");
        assertFalse(uploadRepository.findByUUID(healthy.uuid).orElseThrow().deleted,
                "a file with a real backing blob must not be touched");
    }

    @Test
    void cleanDatabaseFromDeletedFilesKeepsRowsWhenBackendIsUnreachable() {
        StoredFile file = persistFile(LocalDate.now(), false);
        updateSettings(settings -> {
            settings.setStorageBackend(StorageBackend.WEBDAV);
            settings.setWebDavUrl("http://127.0.0.1:1/dav");
        });

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertFalse(isDeleted(file));
    }

    @Test
    void cleanDatabaseFromDeletedFilesKeepsRowsWhenStorageDirectoryIsMissing() throws Exception {
        StoredFile first = persistStoredFile();
        StoredFile second = persistStoredFile();
        updateSettings(settings -> settings.setFileStoragePath(storageDir.resolve("unmounted").toString()));

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertFalse(isDeleted(first));
        assertFalse(isDeleted(second));
    }

    @Test
    void cleanDatabaseFromDeletedFilesKeepsRowsWhenStorageDirectoryIsEmpty() {
        StoredFile first = persistFile(LocalDate.now(), false);
        StoredFile second = persistFile(LocalDate.now(), false);

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertFalse(isDeleted(first));
        assertFalse(isDeleted(second));
    }

    @Test
    void cleanDatabaseFromDeletedFilesKeepsRowsWhenMostFilesAreMissing() throws Exception {
        StoredFile present = persistStoredFile();
        StoredFile first = persistFile(LocalDate.now(), false);
        StoredFile second = persistFile(LocalDate.now(), false);

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertFalse(isDeleted(present));
        assertFalse(isDeleted(first));
        assertFalse(isDeleted(second));
    }

    @Test
    void deleteOldFilesKeepsRowsWhenStorageDirectoryIsMissing() {
        StoredFile expired = persistFile(LocalDate.now().minusDays(40), false);
        updateSettings(settings -> settings.setFileStoragePath(storageDir.resolve("unmounted").toString()));

        scheduleService.deleteOldFiles(30);

        assertFalse(isDeleted(expired));
    }

    @Test
    void cleanDatabaseFromDeletedFilesDeletesOnlyShareSidecarsWithoutALink() throws Exception {
        StoredFile file = persistFile(LocalDate.now(), false);
        write(file.uuid);
        UploadShareLink ready = new UploadShareLink("sweepReady", file, null, null);
        ready.shareKeyHash = "hash";
        UploadShareLink pending = new UploadShareLink("sweepPending", file, null, null);
        pending.shareKeyHash = "hash";
        pending.sidecarReady = false;
        shareTokenRepository.save(ready);
        shareTokenRepository.save(pending);
        String orphan = file.uuid + "-share-sweepGone";
        String unknownUpload = UUID.randomUUID() + "-share-sweepOther";
        write(orphan);
        write(unknownUpload);
        write(file.uuid + "-share-sweepReady");
        write(file.uuid + "-share-sweepPending");

        scheduleService.cleanDatabaseFromDeletedFiles();

        assertFalse(storageService.exists(orphan));
        assertTrue(storageService.exists(file.uuid + "-share-sweepReady"));
        assertTrue(storageService.exists(file.uuid + "-share-sweepPending"));
        assertTrue(storageService.exists(unknownUpload), "a sidecar of an upload this database never held is left alone");
        assertTrue(storageService.exists(file.uuid));
    }

    private void write(String key) throws IOException {
        try (var out = storageService.getOutputStream(key)) {
            out.write("content".getBytes());
        }
    }

    @Test
    void cleanShortLinksRemovesExpiredAndExhaustedTokensButKeepsValidOnes() {
        StoredFile file = persistFile(LocalDate.now(), false);

        UploadShareLink expired = new UploadShareLink("exprd", file, LocalDate.now().minusDays(1), null);
        UploadShareLink exhausted = new UploadShareLink("exhst", file, null, 0);
        UploadShareLink valid = new UploadShareLink("valid", file, LocalDate.now().plusDays(5), 3);
        UploadShareLink unlimited = new UploadShareLink("unlim", file, null, null);
        shareTokenRepository.save(expired);
        shareTokenRepository.save(exhausted);
        shareTokenRepository.save(valid);
        shareTokenRepository.save(unlimited);

        scheduleService.cleanShortLinks();

        assertTrue(shareTokenRepository.findByShareToken("exprd").isEmpty());
        assertTrue(shareTokenRepository.findByShareToken("exhst").isEmpty());
        assertTrue(shareTokenRepository.findByShareToken("valid").isPresent());
        assertTrue(shareTokenRepository.findByShareToken("unlim").isPresent());
    }

    @Test
    void cleanShortLinksIsANoOpWhenNothingIsExpired() {
        StoredFile file = persistFile(LocalDate.now(), false);
        shareTokenRepository.save(new UploadShareLink("stays", file, LocalDate.now().plusDays(1), null));

        assertDoesNotThrow(() -> scheduleService.cleanShortLinks());

        assertTrue(shareTokenRepository.findByShareToken("stays").isPresent());
    }

    @Test
    void cleanShortLinksRemovesExpiredAndExhaustedRedirectLinksButKeepsValidOnes() {
        RedirectLink expired = newRedirectLink("rexprd", LocalDate.now().minusDays(1), null);
        RedirectLink exhausted = newRedirectLink("rexhst", null, 0);
        RedirectLink valid = newRedirectLink("rvalid", LocalDate.now().plusDays(5), 3);
        RedirectLink unlimited = newRedirectLink("runlim", null, null);
        shareTokenRepository.save(expired);
        shareTokenRepository.save(exhausted);
        shareTokenRepository.save(valid);
        shareTokenRepository.save(unlimited);

        scheduleService.cleanShortLinks();

        assertTrue(shareTokenRepository.findByCode("rexprd").isEmpty());
        assertTrue(shareTokenRepository.findByCode("rexhst").isEmpty());
        assertTrue(shareTokenRepository.findByCode("rvalid").isPresent());
        assertTrue(shareTokenRepository.findByCode("runlim").isPresent());
    }

    private RedirectLink newRedirectLink(String code, LocalDate expirationDate, Integer remainingUses) {
        RedirectLink link = new RedirectLink();
        link.code = code;
        link.targetUrl = "https://example.com/" + code;
        link.expirationDate = expirationDate;
        link.remainingUses = remainingUses;
        link.createdAt = LocalDateTime.now();
        return link;
    }
}
