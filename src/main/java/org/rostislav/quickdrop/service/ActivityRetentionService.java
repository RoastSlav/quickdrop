package org.rostislav.quickdrop.service;

import jakarta.annotation.PreDestroy;
import org.rostislav.quickdrop.entity.ActivityLog;
import org.rostislav.quickdrop.model.EventCategory;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.repository.ActivityLogRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.rostislav.quickdrop.util.ActivityLogCsv;
import org.rostislav.quickdrop.util.CronExpressions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Archives and then deletes activity-log rows older than each category's configured retention.
 *
 * <p>Rows are deleted only after the CSV archive has been committed to storage, so a backend
 * outage postpones the purge instead of losing the rows. Archives are never pruned — unlike
 * database backups, each one holds events no other file has.
 */
@Service
public class ActivityRetentionService {
    private static final Logger logger = LoggerFactory.getLogger(ActivityRetentionService.class);

    static final String ARCHIVE_KEY_PREFIX = "activity-archive/";

    private static final Pattern ARCHIVE_KEY =
            Pattern.compile(Pattern.quote(ARCHIVE_KEY_PREFIX) + "[a-z]+-[0-9T-]+\\.csv");

    private static final int BATCH_SIZE = 1000;

    private static final DateTimeFormatter KEY_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss").withLocale(Locale.ROOT);

    private final ApplicationSettingsService applicationSettingsService;
    private final ActivityLogRepository activityLogRepository;
    private final StorageService storageService;
    private final AnalyticsService analyticsService;
    private final ThreadPoolTaskScheduler taskScheduler = new ThreadPoolTaskScheduler();

    private volatile ScheduledFuture<?> scheduledTask;
    private volatile String currentCron;
    private volatile boolean currentlyEnabled;

    public ActivityRetentionService(ApplicationSettingsService applicationSettingsService,
                                    ActivityLogRepository activityLogRepository,
                                    StorageService storageService,
                                    @Lazy AnalyticsService analyticsService) {
        this.applicationSettingsService = applicationSettingsService;
        this.activityLogRepository = activityLogRepository;
        this.storageService = storageService;
        this.analyticsService = analyticsService;
        taskScheduler.setPoolSize(1);
        taskScheduler.initialize();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        updateSchedule(applicationSettingsService.getActivityRetentionCron(),
                applicationSettingsService.isActivityRetentionEnabled());
    }

    @EventListener
    public void onSettingsChanged(SettingsChangedEvent event) {
        updateSchedule(event.settings().getActivityRetentionCron(),
                event.settings().isActivityRetentionEnabled());
    }

    /**
     * Replaces the scheduled sweep with a new cron expression, or cancels it when
     * {@code enabled} is {@code false}. No-ops if already in the requested state.
     */
    public synchronized void updateSchedule(String cronExpression, boolean enabled) {
        if (!enabled) {
            if (scheduledTask != null) {
                scheduledTask.cancel(false);
                scheduledTask = null;
                logger.info("Activity log retention disabled; sweep unscheduled");
            }
            currentCron = null;
            currentlyEnabled = false;
            return;
        }
        if (cronExpression == null || cronExpression.isBlank()) {
            logger.warn("No activity retention cron expression provided; scheduling skipped");
            return;
        }
        cronExpression = CronExpressions.orDefault(cronExpression,
                ApplicationSettingsService.DEFAULT_ACTIVITY_RETENTION_CRON, logger);
        if (currentlyEnabled && cronExpression.equals(currentCron)
                && scheduledTask != null && !scheduledTask.isCancelled()) {
            return;
        }
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }
        scheduledTask = taskScheduler.schedule(this::runSweep, new CronTrigger(cronExpression));
        currentCron = cronExpression;
        currentlyEnabled = true;
        logger.info("Scheduled activity log retention sweep with cron: {}", cronExpression);
    }

    /** Keys of the archives named by purge events still in the activity log. */
    public Set<String> recordedArchiveKeys() {
        Set<String> keys = new LinkedHashSet<>();
        activityLogRepository.findDetailsByEventType(EventType.ACTIVITY_RETENTION_PURGED)
                .forEach(detail -> addArchiveKeys(detail, keys));
        return keys;
    }

    /**
     * Keys of all archives in {@code storage}. Purge events are themselves archived once they
     * expire, so the system archives are read for the keys of older ones.
     */
    public Set<String> archiveKeys(StorageService storage) {
        Set<String> keys = recordedArchiveKeys();
        Deque<String> unread = new ArrayDeque<>(keys);
        String systemPrefix = ARCHIVE_KEY_PREFIX + EventCategory.SYSTEM.name().toLowerCase(Locale.ROOT) + "-";
        String purgeColumn = "," + EventType.ACTIVITY_RETENTION_PURGED.name() + ",";
        while (!unread.isEmpty()) {
            String key = unread.pop();
            if (!key.startsWith(systemPrefix)) {
                continue;
            }
            Set<String> named = new LinkedHashSet<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(storage.getInputStream(key), StandardCharsets.UTF_8))) {
                reader.lines()
                        .filter(line -> line.contains(purgeColumn))
                        .forEach(line -> addArchiveKeys(line, named));
            } catch (IOException | RuntimeException e) {
                logger.warn("Could not read activity archive {}: {}", key, e.getMessage());
            }
            named.stream().filter(keys::add).forEach(unread::add);
        }
        return keys;
    }

    private static void addArchiveKeys(String text, Set<String> keys) {
        if (text == null) {
            return;
        }
        Matcher matcher = ARCHIVE_KEY.matcher(text);
        while (matcher.find()) {
            keys.add(matcher.group());
        }
    }

    /** Sweeps every category once; one category failing doesn't stop the rest. */
    void runSweep() {
        if (!applicationSettingsService.isActivityRetentionEnabled()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        int archived = 0;
        for (EventCategory category : EventCategory.values()) {
            try {
                archived += sweepCategory(category, now);
            } catch (Exception e) {
                logger.warn("Activity retention sweep failed for {}: {}", category, e.getMessage());
                logEvent(EventType.ACTIVITY_RETENTION_FAILED, category + ": " + e.getMessage());
            }
        }
        if (archived > 0) {
            logger.info("Activity retention sweep archived and deleted {} entries", archived);
        }
    }

    /**
     * Archives and deletes one category's expired rows.
     *
     * @return how many rows were archived and deleted
     * @throws Exception if the archive could not be written, leaving the rows for the next run
     */
    private int sweepCategory(EventCategory category, LocalDateTime now) throws Exception {
        int retentionDays = applicationSettingsService.getActivityRetentionDays(category);
        if (retentionDays <= 0) {
            return 0;
        }
        List<EventType> types = typesOf(category);
        LocalDateTime cutoff = now.minusDays(retentionDays);
        if (activityLogRepository.countExpiring(types, cutoff) == 0) {
            return 0;
        }

        String key = ARCHIVE_KEY_PREFIX + category.name().toLowerCase(Locale.ROOT)
                + "-" + now.format(KEY_TIMESTAMP) + ".csv";
        List<Long> archivedIds = new ArrayList<>();

        // Committed on clean close, so anything thrown here skips the delete below.
        try (OutputStream out = storageService.getOutputStream(key);
             Writer writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8))) {
            ActivityLogCsv.writeHeader(writer);
            // Offset paging is safe: nothing is deleted until the archive is committed.
            int page = 0;
            List<ActivityLog> batch;
            while (!(batch = activityLogRepository.findExpiringBatch(types, cutoff,
                    PageRequest.of(page, BATCH_SIZE))).isEmpty()) {
                for (ActivityLog log : batch) {
                    ActivityLogCsv.writeRow(writer, log);
                    archivedIds.add(log.getId());
                }
                if (batch.size() < BATCH_SIZE) {
                    break;
                }
                page++;
            }
        }

        deleteArchived(archivedIds);
        logEvent(EventType.ACTIVITY_RETENTION_PURGED,
                category + ": " + String.format(Locale.ROOT, "%,d", archivedIds.size())
                        + " entries older than " + retentionDays + " days archived to " + key);
        return archivedIds.size();
    }

    /** Batched so a large sweep doesn't build one enormous IN clause. */
    private void deleteArchived(List<Long> ids) {
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            activityLogRepository.deleteAllByIdInBatch(ids.subList(from, Math.min(from + BATCH_SIZE, ids.size())));
        }
    }

    private static List<EventType> typesOf(EventCategory category) {
        return Arrays.stream(EventType.values()).filter(t -> t.getCategory() == category).toList();
    }

    private void logEvent(EventType eventType, String detail) {
        try {
            analyticsService.logEvent(eventType, null, null, detail);
        } catch (Exception e) {
            logger.warn("Failed to record activity retention event: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
        }
        taskScheduler.shutdown();
    }
}
