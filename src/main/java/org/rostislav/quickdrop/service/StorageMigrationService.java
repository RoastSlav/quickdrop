package org.rostislav.quickdrop.service;

import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Copies files between any two configured storage backends.
 *
 * <p>Migration runs in a single background thread. Progress is tracked via atomic
 * counters readable at any time via {@link #getState()}. The source backend is not
 * modified — the operator verifies the migrated data before switching the active backend.
 * Every object the database or activity log refers to is either copied or reported as failed.
 *
 * <p>All backend services are injected directly so the migration can read from one
 * and write to the other regardless of which backend is currently selected in settings.
 */
@Service
public class StorageMigrationService {
    private static final Logger logger = LoggerFactory.getLogger(StorageMigrationService.class);

    private final Map<StorageBackend, StorageService> serviceMap;

    public enum MigrationStatus {IDLE, RUNNING, COMPLETED, COMPLETED_WITH_ERRORS, FAILED}

    public record MigrationState(
            MigrationStatus status,
            MigrationDirection direction,
            int total,
            int migrated,
            int failed,
            List<String> errors
    ) {}

    private final UploadRepository uploadRepository;
    private final ShortLinkRepository shortLinkRepository;
    private final ActivityRetentionService activityRetentionService;

    public StorageMigrationService(UploadRepository uploadRepository,
                                   ShortLinkRepository shortLinkRepository,
                                   ActivityRetentionService activityRetentionService,
                                   LocalStorageService localStorage,
                                   S3StorageService s3Storage,
                                   AzureBlobStorageService azureStorage,
                                   SftpStorageService sftpStorage,
                                   WebDavStorageService webDavStorage) {
        this.uploadRepository = uploadRepository;
        this.shortLinkRepository = shortLinkRepository;
        this.activityRetentionService = activityRetentionService;
        Map<StorageBackend, StorageService> map = new EnumMap<>(StorageBackend.class);
        map.put(StorageBackend.LOCAL, localStorage);
        map.put(StorageBackend.S3, s3Storage);
        map.put(StorageBackend.AZURE, azureStorage);
        map.put(StorageBackend.SFTP, sftpStorage);
        map.put(StorageBackend.WEBDAV, webDavStorage);
        this.serviceMap = map;
    }

    private volatile MigrationStatus status = MigrationStatus.IDLE;
    private volatile MigrationDirection direction;
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger migrated = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private final List<String> errors = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "storage-migration");
        t.setDaemon(true);
        return t;
    });

    private StorageService storageServiceFor(StorageBackend backend) {
        StorageService svc = serviceMap.get(backend);
        if (svc == null) throw new IllegalArgumentException("No storage service for backend: " + backend);
        return svc;
    }

    private void runMigration(MigrationDirection dir) {
        StorageService source = storageServiceFor(dir.source());
        StorageService dest = storageServiceFor(dir.dest());

        try {
            Set<String> attempted = new HashSet<>();
            Map<String, String> failures = new HashMap<>();
            Set<String> pending = keysToCopy(source);
            while (!pending.isEmpty()) {
                total.addAndGet(pending.size());
                logger.info("Storage migration {} → {}: {} objects to copy", dir.source(), dir.dest(), pending.size());
                for (String key : pending) {
                    attempted.add(key);
                    try {
                        copyKey(key, source, dest);
                        migrated.incrementAndGet();
                    } catch (Exception e) {
                        recordFailure(failures, key, e);
                    }
                }

                // Uploads and share links are created and removed while a pass runs.
                Set<String> current = keysToCopy(source);
                forgetRemovedKeys(failures, current);
                current.removeAll(attempted);
                pending = current;
            }

            status = failed.get() == 0 ? MigrationStatus.COMPLETED : MigrationStatus.COMPLETED_WITH_ERRORS;
            logger.info("Storage migration complete — migrated: {}, failed: {}", migrated.get(), failed.get());
        } catch (Exception e) {
            status = MigrationStatus.FAILED;
            errors.add("Fatal: " + e.getMessage());
            logger.error("Storage migration aborted: {}", e.getMessage(), e);
        }
    }

    private void recordFailure(Map<String, String> failures, String key, Exception e) {
        String error = key + ": " + e.getMessage();
        failures.put(key, error);
        errors.add(error);
        failed.incrementAndGet();
        logger.error("Migration failed for key {}: {}", key, e.getMessage());
    }

    /** A failed key whose upload or link has since been removed has nothing left to copy. */
    private void forgetRemovedKeys(Map<String, String> failures, Set<String> current) {
        failures.entrySet().removeIf(failure -> {
            // Archives are never removed, so one that drops out of the listing still counts.
            if (current.contains(failure.getKey())
                    || failure.getKey().startsWith(ActivityRetentionService.ARCHIVE_KEY_PREFIX)) {
                return false;
            }
            errors.remove(failure.getValue());
            failed.decrementAndGet();
            total.decrementAndGet();
            return true;
        });
    }

    /**
     * Derived entirely from the database with no storage I/O, so it's safe to call as a
     * lightweight pre-flight check. Archives named only inside other archives are not counted.
     */
    public int countObjects() {
        Set<String> keys = databaseKeys();
        keys.addAll(activityRetentionService.recordedArchiveKeys());
        return keys.size();
    }

    /** Returns the current migration state snapshot. */
    public MigrationState getState() {
        return new MigrationState(status, direction, total.get(), migrated.get(), failed.get(),
                List.copyOf(errors));
    }

    /**
     * Starts a background migration in the given direction.
     *
     * @throws IllegalArgumentException if source and destination are the same backend
     * @throws IllegalStateException    if a migration is already running
     */
    public synchronized void start(MigrationDirection dir) {
        // Opening the destination truncates it, which would destroy the file being read.
        if (dir.source() == dir.dest()) {
            throw new IllegalArgumentException("Source and destination must be different backends");
        }
        if (status == MigrationStatus.RUNNING) {
            throw new IllegalStateException("A migration is already in progress");
        }
        this.direction = dir;
        this.status = MigrationStatus.RUNNING;
        total.set(0);
        migrated.set(0);
        failed.set(0);
        errors.clear();
        executor.submit(() -> runMigration(dir));
    }

    /** Describes a migration operation as a source/destination pair of backends. */
    public record MigrationDirection(StorageBackend source, StorageBackend dest) {
    }

    private Set<String> keysToCopy(StorageService source) {
        Set<String> keys = databaseKeys();
        // An archive that can't be read here fails to copy too, which reports it.
        keys.addAll(activityRetentionService.archiveKeys(source));
        return keys;
    }

    private Set<String> databaseKeys() {
        // Main file objects — use a UUID-only projection to avoid loading full entities.
        Set<String> keys = new LinkedHashSet<>(uploadRepository.findAllActiveUuids());
        // Encrypted share sidecars — use a native JOIN query so orphaned tokens
        // (share_token rows whose upload was deleted) are skipped safely.
        keys.addAll(shortLinkRepository.findShareSidecarKeys());
        return keys;
    }

    private void copyKey(String key, StorageService source, StorageService dest) throws IOException {
        // The local backend writes in place, so such a sidecar reads as a valid but short file.
        if (key.contains("-share-") && shortLinkRepository.findPendingShareSidecarKeys().contains(key)) {
            throw new IOException("Share link is still being encrypted; run the migration again");
        }
        try (InputStream in = source.getInputStream(key)) {
            OutputStream out = dest.getOutputStream(key);
            try (out) {
                in.transferTo(out);
            } catch (IOException | RuntimeException e) {
                // Closing the stream commits whatever was written before the failure.
                deletePartialCopy(key, dest, e);
                throw e;
            }
        }
    }

    private void deletePartialCopy(String key, StorageService dest, Exception cause) throws IOException {
        if (!dest.delete(key)) {
            throw new IOException(cause.getMessage() + " (the partial copy could not be deleted)", cause);
        }
    }
}
