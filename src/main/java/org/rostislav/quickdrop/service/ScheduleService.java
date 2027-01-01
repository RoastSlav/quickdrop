package org.rostislav.quickdrop.service;

import jakarta.annotation.PreDestroy;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.rostislav.quickdrop.util.CronExpressions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;

import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages scheduled tasks for file lifecycle management.
 *
 * <p>Two categories of jobs are handled:
 * <ol>
 *   <li><strong>Dynamic cleanup job</strong> — runs on a user-configurable cron expression
 *       (set in application settings) and deletes files older than the configured
 *       {@code maxFileLifeTime}. Rescheduled at runtime, without an app restart, via
 *       {@link #onSettingsChanged} whenever the admin saves new settings.</li>
 *   <li><strong>Fixed maintenance jobs</strong> — run on hardcoded cron expressions:
 *     <ul>
 *       <li>03:00 daily — {@link #cleanDatabaseFromDeletedFiles()}: soft-deletes records
 *           for uploads whose physical file no longer exists on disk (e.g. manually removed).</li>
 *       <li>03:30 daily — {@link #cleanShortLinks()}: purges expired or exhausted
 *           short links (upload-share and redirect).</li>
 *     </ul>
 *   </li>
 * </ol>
 */
@Service
public class ScheduleService {
    private static final Logger logger = LoggerFactory.getLogger(ScheduleService.class);
    private static final Pattern SHARE_SIDECAR_KEY = Pattern.compile("([^/]+)-share-([^/]+)");
    private final UploadRepository uploadRepository;
    private final FileLifecycleService fileLifecycleService;
    private final FileQueryService fileQueryService;
    private final FileDownloadService fileDownloadService;
    private final ThreadPoolTaskScheduler taskScheduler = new ThreadPoolTaskScheduler();
    private final ShortLinkRepository shortLinkRepository;
    private final ApplicationSettingsService applicationSettingsService;
    private final StorageService storageService;
    private final ScheduleTransactionHelper scheduleTransactionHelper;
    private ScheduledFuture<?> scheduledTask;

    private volatile String currentCron;
    private volatile long currentMaxFileLifeTime = -1;

    public ScheduleService(UploadRepository uploadRepository,
                           FileLifecycleService fileLifecycleService,
                           FileQueryService fileQueryService,
                           FileDownloadService fileDownloadService,
                           ShortLinkRepository shortLinkRepository,
                           ApplicationSettingsService applicationSettingsService,
                           StorageService storageService,
                           ScheduleTransactionHelper scheduleTransactionHelper) {
        this.uploadRepository = uploadRepository;
        this.fileLifecycleService = fileLifecycleService;
        this.fileQueryService = fileQueryService;
        this.fileDownloadService = fileDownloadService;
        taskScheduler.setPoolSize(1);
        taskScheduler.initialize();
        this.shortLinkRepository = shortLinkRepository;
        this.applicationSettingsService = applicationSettingsService;
        this.storageService = storageService;
        this.scheduleTransactionHelper = scheduleTransactionHelper;
    }

    /** Reschedules the dynamic cleanup job whenever the admin saves new settings. */
    @EventListener
    public void onSettingsChanged(SettingsChangedEvent event) {
        updateSchedule(event.settings().getFileDeletionCron(), event.settings().getMaxFileLifeTime());
    }

    /**
     * Replaces the dynamic file-deletion schedule with a new cron expression.
     *
     * <p>If the expression and lifetime match the currently running schedule, the call
     * is a no-op. If a task is already scheduled, it is cancelled (without interrupting
     * a running execution) before the new task is registered.
     *
     * <p>Synchronised to prevent two concurrent settings saves from registering
     * duplicate tasks when both pass the equality guard at the same time.
     *
     * @param cronExpression  Spring-compatible 6-field cron expression
     * @param maxFileLifeTime maximum file age in days; files older than this are deleted
     */
    public synchronized void updateSchedule(String cronExpression, long maxFileLifeTime) {
        if (cronExpression == null || cronExpression.isBlank()) {
            logger.warn("No cron expression provided; cleanup scheduling skipped");
            return;
        }
        cronExpression = CronExpressions.orDefault(cronExpression,
                ApplicationSettingsService.DEFAULT_FILE_DELETION_CRON, logger);

        if (cronExpression.equals(currentCron) && maxFileLifeTime == currentMaxFileLifeTime
                && scheduledTask != null && !scheduledTask.isCancelled()) {
            logger.debug("Schedule unchanged (cron={}, maxLife={}d), skipping reschedule", cronExpression, maxFileLifeTime);
            return;
        }

        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }

        scheduledTask = taskScheduler.schedule(
                () -> deleteOldFiles(maxFileLifeTime),
                new CronTrigger(cronExpression)
        );

        currentCron = cronExpression;
        currentMaxFileLifeTime = maxFileLifeTime;
        logger.info("Scheduled cleanup with cron: {} and max life: {} days", cronExpression, maxFileLifeTime);
    }

    @PreDestroy
    public void shutdown() {
        logger.info("Shutting down file cleanup scheduler");
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }
        taskScheduler.shutdown();
    }

    /**
     * Deletes uploads (files and pastes) that have exceeded the configured maximum lifetime.
     *
     * <p>Only uploads with {@code keepIndefinitely = false} and an {@code uploadDate}
     * strictly before {@code today - maxFileLifeTime} are eligible. Each one is deleted on
     * its own, and one whose bytes cannot be removed from storage stays live.
     *
     * @param maxFileLifeTime maximum upload age in days
     */
    public void deleteOldFiles(long maxFileLifeTime) {
        logger.info("Deleting old files (max life: {} days)", maxFileLifeTime);
        LocalDate thresholdDate = LocalDate.now().minusDays(maxFileLifeTime);
        List<Upload> filesForDeletion = uploadRepository.getUploadsForDeletion(thresholdDate);

        if (filesForDeletion.isEmpty()) {
            logger.info("No files eligible for deletion (threshold date: {})", thresholdDate);
            return;
        }

        int deleted = 0;
        for (Upload file : filesForDeletion) {
            logger.info("Attempting to delete expired upload: {}", file);
            try {
                if (fileLifecycleService.deleteFileFromDatabaseAndFileSystem(file.uuid, null, null)) {
                    deleted++;
                } else {
                    logger.error("Failed to delete expired upload: {}", file);
                }
            } catch (RuntimeException e) {
                logger.error("Failed to delete expired upload: {}", file, e);
            }
        }
        logger.info("Deleted {} of {} expired files (threshold date: {})",
                deleted, filesForDeletion.size(), thresholdDate);
    }

    /**
     * Soft-deletes records for uploads whose physical file no longer exists on disk
     * (e.g. the file was removed manually from the filesystem), then removes any
     * {@code {uuid}-decrypted} sidecar files whose share tokens have all expired or
     * been exhausted, and {@code {uuid}-share-{code}} sidecars whose link no longer exists.
     *
     * <p>Only non-deleted records are scanned; uploads that were already soft-deleted
     * legitimately have no file on disk and are skipped.
     *
     * <p>Nothing is removed when the backend is unreachable or a check fails. No record is
     * removed when more than half of the files are missing, which points at a detached
     * volume or a wrong storage setting rather than at individually removed files.
     *
     * <p>Runs daily at 03:00.
     */
    @Scheduled(cron = "0 0 3 * * *")
    public void cleanDatabaseFromDeletedFiles() {
        logger.info("Cleaning database from deleted files");
        if (!storageService.isReachable()) {
            logger.warn("Storage backend is unreachable, skipping the missing-file cleanup");
            return;
        }

        List<String> uuidsToRemove = new ArrayList<>();
        int page = 0;
        final int BATCH_SIZE = 100;
        Page<Upload> batch;
        try {
            do {
                batch = uploadRepository.findAllNotDeleted(PageRequest.of(page++, BATCH_SIZE));
                for (Upload file : batch) {
                    if (!fileQueryService.fileExistsInFileSystem(file.uuid)) {
                        uuidsToRemove.add(file.uuid);
                    }
                }
            } while (batch.hasNext());
        } catch (UncheckedIOException e) {
            logger.error("Storage check failed, aborting the missing-file cleanup", e);
            return;
        }

        storageService.listKeySuffix("-decrypted").forEach(key -> {
            String uuid = key.replace("-decrypted", "");
            uploadRepository.findByUUID(uuid).ifPresentOrElse(
                    file -> {
                        if (!shortLinkRepository.existsValidTokenForFile(file, LocalDate.now())) {
                            storageService.delete(key);
                            logger.info("Deleted legacy decrypted sidecar: {}", key);
                        }
                    },
                    () -> {
                        storageService.delete(key);
                        logger.info("Deleted orphaned legacy sidecar: {}", key);
                    }
            );
        });

        long scanned = batch.getTotalElements();
        if (uuidsToRemove.size() * 2L > scanned) {
            logger.error("{} of {} uploads have no file in storage, keeping all records. Check that the storage "
                    + "volume is mounted and that the storage path and backend are correct.",
                    uuidsToRemove.size(), scanned);
        } else if (!uuidsToRemove.isEmpty()) {
            // Delegate to the helper so each removeFileFromDatabase call is wrapped in a transaction.
            scheduleTransactionHelper.softDeleteByUuids(uuidsToRemove);
            logger.info("Removed {} database records for missing files", uuidsToRemove.size());
        }

        deleteOrphanedShareSidecars();
    }

    private void deleteOrphanedShareSidecars() {
        // Empty suffix lists everything: share keys end in the link code
        for (String key : storageService.listKeySuffix("")) {
            Matcher matcher = SHARE_SIDECAR_KEY.matcher(key);
            // A link is saved before its sidecar is written, so one still being written has a link.
            // Uploads this database never held may belong to another instance on the same storage.
            if (matcher.matches()
                    && !shortLinkRepository.existsByShareToken(matcher.group(2))
                    && uploadRepository.findByUUID(matcher.group(1)).isPresent()) {
                storageService.delete(key);
                logger.info("Deleted orphaned share sidecar: {}", key);
            }
        }
    }

    /**
     * Deletes short links (both upload-share and redirect) that have either passed their
     * expiry date or exhausted their use allowance. Upload-share links also have their
     * associated re-encrypted sidecars removed. Runs daily at 03:30.
     *
     * <p>DB rows are deleted and committed first, so that a failure before the sidecar
     * cleanup leaves an unreferenced sidecar rather than a link without one.
     */
    @Scheduled(cron = "0 30 3 * * *")
    public void cleanShortLinks() {
        logger.info("Cleaning invalid short links");
        List<UploadShareLink> expiredShareLinks = shortLinkRepository.getShareTokenEntitiesForDeletion(LocalDate.now());
        if (!expiredShareLinks.isEmpty()) {
            scheduleTransactionHelper.deleteExpiredShareTokens(expiredShareLinks);
            expiredShareLinks.forEach(fileDownloadService::deleteShareSidecar);
            logger.info("Deleted {} invalid upload-share links", expiredShareLinks.size());
        } else {
            logger.debug("No invalid upload-share links found");
        }

        List<RedirectLink> expiredRedirectLinks = shortLinkRepository.getRedirectLinksForDeletion(LocalDate.now());
        if (!expiredRedirectLinks.isEmpty()) {
            scheduleTransactionHelper.deleteExpiredRedirectLinks(expiredRedirectLinks);
            logger.info("Deleted {} invalid redirect links", expiredRedirectLinks.size());
        } else {
            logger.debug("No invalid redirect links found");
        }
    }
}
