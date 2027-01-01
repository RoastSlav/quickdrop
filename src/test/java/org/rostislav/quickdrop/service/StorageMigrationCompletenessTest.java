package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rostislav.quickdrop.entity.ActivityLog;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.repository.ActivityLogRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.S3StorageService;
import org.rostislav.quickdrop.storage.StorageBackend;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Runs a LOCAL to S3 migration against the real database and local storage. */
class StorageMigrationCompletenessTest extends QuickdropIntegrationTest {

    @Autowired
    private StorageMigrationService migrationService;
    @Autowired
    private ActivityLogRepository activityLogRepository;
    @Autowired
    private UploadRepository uploadRepository;
    @Autowired
    private ShortLinkRepository shortLinkRepository;
    @MockitoBean
    private S3StorageService s3Storage;

    private final Map<String, ByteArrayOutputStream> copied = new ConcurrentHashMap<>();

    @BeforeEach
    void captureCopies() throws IOException {
        activityLogRepository.deleteAll();
        shortLinkRepository.deleteAll();
        uploadRepository.deleteAll();
        copied.clear();
        when(s3Storage.getOutputStream(anyString())).thenAnswer(inv -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copied.put(inv.getArgument(0), out);
            return out;
        });
    }

    private void store(String key, String content) throws IOException {
        Path path = storageDir.resolve(key);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private void logPurge(String archiveKey) {
        ActivityLog entry = new ActivityLog(EventType.ACTIVITY_RETENTION_PURGED, null, null);
        entry.setDetail("SYSTEM: 1,000 entries older than 365 days archived to " + archiveKey);
        activityLogRepository.save(entry);
    }

    private StorageMigrationService.MigrationState migrate() throws InterruptedException {
        migrationService.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));
        while (migrationService.getState().status() == StorageMigrationService.MigrationStatus.RUNNING) {
            Thread.sleep(20);
        }
        return migrationService.getState();
    }

    @Test
    @Timeout(30)
    void activityArchivesAreCopied() throws Exception {
        String key = "activity-archive/file-2026-01-01T03-30-00.csv";
        store(key, "header\r\n");
        logPurge(key);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED, migrate().status());

        assertEquals("header\r\n", copied.get(key).toString());
    }

    @Test
    @Timeout(30)
    void archivesNamedOnlyInsideAnOlderSystemArchiveAreCopied() throws Exception {
        String older = "activity-archive/admin-2025-01-01T03-30-00.csv";
        String system = "activity-archive/system-2026-01-01T03-30-00.csv";
        store(older, "header\r\n");
        store(system, "2025-01-01T03:30:00,ACTIVITY_RETENTION_PURGED,SYSTEM,,,,,"
                + "\"ADMIN: 1,000 entries older than 365 days archived to " + older + "\"\r\n");
        logPurge(system);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED, migrate().status());

        assertTrue(copied.containsKey(system));
        assertTrue(copied.containsKey(older));
    }

    @Test
    @Timeout(30)
    void missingArchiveIsReportedAsFailure() throws Exception {
        String key = "activity-archive/file-2026-01-01T03-30-00.csv";
        logPurge(key);

        StorageMigrationService.MigrationState state = migrate();

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED_WITH_ERRORS, state.status());
        assertTrue(state.errors().get(0).contains(key));
    }

    @Test
    @Timeout(30)
    void shareCopyStillBeingEncryptedIsReportedAsFailure() throws Exception {
        StoredFile file = new StoredFile();
        file.name = "secret.txt";
        file.uuid = UUID.randomUUID().toString();
        file.size = 4;
        uploadRepository.save(file);
        UploadShareLink link = new UploadShareLink("pendingcode", file, null, null);
        link.createdAt = LocalDateTime.now();
        link.shareKeyHash = "hash";
        link.sidecarReady = false;
        shortLinkRepository.save(link);
        String sidecar = file.uuid + "-share-pendingcode";
        store(file.uuid, "data");
        store(sidecar, "ha");

        StorageMigrationService.MigrationState state = migrate();

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED_WITH_ERRORS, state.status());
        assertEquals(1, state.failed());
        assertTrue(state.errors().get(0).contains(sidecar));
        assertTrue(copied.containsKey(file.uuid));
        assertFalse(copied.containsKey(sidecar));
    }
}
