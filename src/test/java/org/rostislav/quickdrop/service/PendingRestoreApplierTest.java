package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PendingRestoreApplierTest {

    @TempDir
    private Path tempDir;

    @Test
    void applyIfPending_noOpsWhenNothingStaged() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Files.writeString(dbFile, "untouched");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertEquals("untouched", Files.readString(dbFile));
    }

    @Test
    void applyIfPending_swapsInStagedFileAndCleansUpSidecarsAndMarker() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Path walFile = Path.of(dbFile + "-wal");
        Path shmFile = Path.of(dbFile + "-shm");
        Path pending = Path.of(dbFile + PendingRestoreApplier.PENDING_SUFFIX);
        Files.writeString(dbFile, "stale-live-content");
        Files.writeString(walFile, "stale-wal");
        Files.writeString(shmFile, "stale-shm");
        Files.writeString(pending, "restored-content");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertEquals("restored-content", Files.readString(dbFile));
        assertFalse(Files.exists(walFile), "stale -wal must be removed so it isn't replayed against the restored file");
        assertFalse(Files.exists(shmFile), "stale -shm must be removed");
        assertFalse(Files.exists(pending), "the staging marker must be consumed");
    }

    @Test
    void applyIfPending_keepsThePreviousDatabaseAsACopy() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Files.writeString(dbFile, "previous-content");
        Files.writeString(Path.of(dbFile + PendingRestoreApplier.PENDING_SUFFIX), "restored-content");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertEquals("previous-content", Files.readString(Path.of(dbFile + ".pre-restore")));
    }

    @Test
    void applyIfPending_copyIncludesChangesStillInTheWriteAheadLog() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Path source = tempDir.resolve("source.db");
        // Copying an open database with checkpoints off leaves the row only in the -wal file,
        // which is what a killed process leaves behind.
        try (var connection = java.sql.DriverManager.getConnection(SqliteFixtures.url(source));
             var statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA wal_autocheckpoint=0");
            statement.execute("CREATE TABLE t(x INTEGER)");
            statement.execute("INSERT INTO t VALUES (42)");
            Files.copy(source, dbFile);
            Files.copy(Path.of(source + "-wal"), Path.of(dbFile + "-wal"));
        }
        SqliteFixtures.database(Path.of(dbFile + PendingRestoreApplier.PENDING_SUFFIX), "CREATE TABLE restored(x INTEGER)");

        PendingRestoreApplier.applyIfPending(dbFile);

        try (var connection = java.sql.DriverManager.getConnection(SqliteFixtures.url(Path.of(dbFile + ".pre-restore")));
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT x FROM t")) {
            assertTrue(rows.next());
            assertEquals(42, rows.getInt(1));
        }
        assertFalse(Files.exists(Path.of(dbFile + "-wal")), "the previous -wal must not be replayed into the restored file");
    }

    @Test
    void applyIfPending_damagedDatabaseIsCopiedTogetherWithItsWriteAheadLog() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Files.writeString(dbFile, "damaged-database");
        Files.writeString(Path.of(dbFile + "-wal"), "damaged-wal");
        Files.writeString(Path.of(dbFile + PendingRestoreApplier.PENDING_SUFFIX), "restored-content");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertEquals("damaged-database", Files.readString(Path.of(dbFile + ".pre-restore")));
        assertEquals("damaged-wal", Files.readString(Path.of(dbFile + ".pre-restore-wal")));
        assertEquals("restored-content", Files.readString(dbFile));
    }

    @Test
    void applyIfPending_removesTheWriteAheadLogOfAnEarlierCopy() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Files.writeString(dbFile, "previous-content");
        Files.writeString(Path.of(dbFile + ".pre-restore-wal"), "earlier-wal");
        Files.writeString(Path.of(dbFile + PendingRestoreApplier.PENDING_SUFFIX), "restored-content");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertFalse(Files.exists(Path.of(dbFile + ".pre-restore-wal")),
                "an earlier copy's -wal must not be paired with the new copy");
    }

    @Test
    void restoreBackup_thenApplyIfPending_endToEndRoundTrip() throws Exception {
        Path dbFile = tempDir.resolve("quickdrop.db");
        Path backupDir = tempDir.resolve("db-backups");
        Files.writeString(dbFile, "original-live-content");

        // restoreBackup only accepts a real QuickDrop database. Neither it nor applyIfPending
        // touches applicationSettingsService/analyticsService/dataSource -- only createBackup() does.
        Path backupFile = backupDir.resolve("quickdrop-2026-01-01T00-00-00-000.db");
        Files.createDirectories(backupDir);
        SqliteFixtures.quickDropDatabase(backupFile, "latest");
        byte[] backupBytes = Files.readAllBytes(backupFile);

        BackupService backupService = new BackupService(null, null, null, null, dbFile, backupDir);
        backupService.restoreBackup(backupFile.getFileName().toString());

        assertEquals("original-live-content", Files.readString(dbFile),
                "restoreBackup alone must not have touched the live file yet");

        PendingRestoreApplier.applyIfPending(dbFile);

        assertArrayEquals(backupBytes, Files.readAllBytes(dbFile),
                "applying the staged restore must swap in the backup's exact content");
    }
}
