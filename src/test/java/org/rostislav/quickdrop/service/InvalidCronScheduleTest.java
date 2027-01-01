package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

/**
 * A stored cron expression that does not parse must not stop the application from starting:
 * each scheduler runs on its default schedule instead.
 */
class InvalidCronScheduleTest {

    private static final String FIVE_FIELDS = "30 3 * * *";

    private static void assertScheduled(Object service) {
        assertNotNull(ReflectionTestUtils.getField(service, "scheduledTask"));
    }

    @Test
    void fileCleanupStillRuns() {
        ScheduleService service = new ScheduleService(null, null, null, null, null, null, null, null);

        service.updateSchedule(FIVE_FIELDS, 30);

        assertScheduled(service);
    }

    @Test
    void activityRetentionStillRuns() {
        ActivityRetentionService service = new ActivityRetentionService(
                mock(ApplicationSettingsService.class), null, null, null);

        service.updateSchedule(FIVE_FIELDS, true);

        assertScheduled(service);
        service.shutdown();
    }

    @Test
    void reputationSyncStillRuns() {
        ReputationSyncService service = new ReputationSyncService(
                mock(ApplicationSettingsService.class), null, null, null, null);

        service.updateSchedule(FIVE_FIELDS);

        assertScheduled(service);
        service.shutdown();
    }

    @Test
    void backupsStillRun(@TempDir Path dir) {
        BackupService service = new BackupService(null, null, null, null, dir.resolve("quickdrop.db"), dir);

        service.updateSchedule(FIVE_FIELDS, true);

        assertScheduled(service);
        service.shutdown();
    }
}
