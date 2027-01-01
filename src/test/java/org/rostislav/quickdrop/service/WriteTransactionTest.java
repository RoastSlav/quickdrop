package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.repository.FileRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.sqlite.SQLiteConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Write transactions under contention: locking, and the order of database and storage changes. */
@TestPropertySource(properties =
        "spring.datasource.url=jdbc:sqlite:target/test-data/${random.uuid}.db?journal_mode=WAL&busy_timeout=500")
class WriteTransactionTest extends QuickdropIntegrationTest {

    @Autowired
    private ScheduleService scheduleService;
    @Autowired
    private FileLifecycleService fileLifecycleService;
    @Autowired
    private FileRepository fileRepository;
    @Autowired
    private UploadRepository uploadRepository;
    @Autowired
    private ShortLinkRepository shortLinkRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private DataSource dataSource;
    @MockitoSpyBean
    private StorageService storageService;
    @MockitoSpyBean
    private NotificationService notificationService;

    private final List<CompletableFuture<Void>> writers = new ArrayList<>();

    @AfterEach
    void removeFixtures() {
        writers.forEach(writer -> writer.exceptionally(e -> null).join());
        shortLinkRepository.deleteAll();
        fileRepository.findAll().forEach(file -> {
            file.keepIndefinitely = true;
            fileRepository.save(file);
        });
    }

    @Test
    void readThenWriteTransactionSurvivesAConcurrentWriter() {
        StoredFile file = persistFile();

        assertDoesNotThrow(() -> transactionTemplate.executeWithoutResult(status -> {
            StoredFile loaded = fileRepository.findById(file.id).orElseThrow();
            writeFromAnotherConnection(file);
            loaded.name = "renamed.txt";
            fileRepository.saveAndFlush(loaded);
        }));
    }

    @Test
    void expiryCleanupStaysConsistentWhenAnotherConnectionWritesMidway() throws IOException {
        StoredFile first = persistExpiredFile();
        StoredFile second = persistExpiredFile();
        doAnswer(invocation -> {
            writeFromAnotherConnection(first);
            return invocation.callRealMethod();
        }).when(notificationService).notifyFileAction(any(), eq(EventType.DELETION));

        scheduleService.deleteOldFiles(30);

        for (StoredFile file : List.of(first, second)) {
            assertTrue(reload(file).deleted);
            assertFalse(storageService.exists(file.uuid));
        }
    }

    @Test
    void expiryCleanupThatCannotWriteLeavesTheBytesInPlace() throws Exception {
        StoredFile file = persistExpiredFile();

        whileAnotherConnectionHoldsTheWriteLock(() -> runIgnoringFailure(() -> scheduleService.deleteOldFiles(30)));

        assertFalse(reload(file).deleted);
        assertTrue(storageService.exists(file.uuid));
        assertPooledConnectionsAreInAutoCommit();

        scheduleService.deleteOldFiles(30);

        assertTrue(reload(file).deleted);
        assertFalse(storageService.exists(file.uuid));
    }

    @Test
    void shortLinkCleanupThatCannotWriteKeepsTheSidecar() throws Exception {
        StoredFile file = persistFile();
        String sidecar = persistShareLinkWithSidecar(file, LocalDate.now().minusDays(1));

        whileAnotherConnectionHoldsTheWriteLock(() -> runIgnoringFailure(scheduleService::cleanShortLinks));

        assertEquals(1, shortLinkRepository.findAllByFile(file).size());
        assertTrue(storageService.exists(sidecar));

        scheduleService.cleanShortLinks();

        assertTrue(shortLinkRepository.findAllByFile(file).isEmpty());
        assertFalse(storageService.exists(sidecar));
    }

    @Test
    void storageIsDeletedWithoutHoldingTheWriteLock() throws IOException {
        StoredFile file = persistFile();
        String sidecar = persistShareLinkWithSidecar(file, null);
        List<String> deletedWhileLocked = new ArrayList<>();
        doAnswer(invocation -> {
            if (!canWrite(file)) {
                deletedWhileLocked.add(invocation.getArgument(0));
            }
            return invocation.callRealMethod();
        }).when(storageService).delete(anyString());

        assertTrue(fileLifecycleService.deleteFileFromDatabaseAndFileSystem(file.uuid, null, null));

        assertEquals(List.of(), deletedWhileLocked);
        assertFalse(storageService.exists(file.uuid));
        assertFalse(storageService.exists(sidecar));
    }

    @Test
    void uploadStaysLiveWhenItsBytesCannotBeDeleted() throws IOException {
        StoredFile file = persistExpiredFile();
        doReturn(false).when(storageService).delete(file.uuid);

        assertFalse(fileLifecycleService.deleteFileFromDatabaseAndFileSystem(file.uuid, null, null));
        scheduleService.deleteOldFiles(30);

        assertFalse(reload(file).deleted);
        assertTrue(storageService.exists(file.uuid));

        doThrow(new IllegalStateException("backend gone")).when(storageService).delete(file.uuid);

        assertFalse(fileLifecycleService.deleteFileFromDatabaseAndFileSystem(file.uuid, null, null));
        assertFalse(reload(file).deleted);
    }

    @Test
    void readOnlyTransactionsDoNotWaitForTheWriteLock() throws Exception {
        StoredFile file = persistFile();

        whileAnotherConnectionHoldsTheWriteLock(() -> {
            assertTrue(fileRepository.findById(file.id).isPresent());
            assertTrue(uploadRepository.findByUUID(file.uuid).isPresent());
            assertTrue(fileRepository.count() > 0);
        });
    }

    private StoredFile persistFile() {
        StoredFile file = new StoredFile();
        file.uuid = UUID.randomUUID().toString();
        file.name = "f-" + file.uuid + ".txt";
        file.size = 5;
        StoredFile saved = fileRepository.save(file);
        write(saved.uuid);
        return saved;
    }

    private StoredFile persistExpiredFile() {
        StoredFile file = persistFile();
        // @PrePersist stamps today's date on insert, so the age has to be set afterwards.
        file.uploadDate = LocalDate.now().minusDays(40);
        return fileRepository.save(file);
    }

    private String persistShareLinkWithSidecar(StoredFile file, LocalDate expirationDate) {
        String code = UUID.randomUUID().toString().substring(0, 8);
        UploadShareLink link = new UploadShareLink(code, file, expirationDate, null);
        link.shareKeyHash = "hash";
        shortLinkRepository.save(link);
        String sidecar = file.uuid + "-share-" + code;
        write(sidecar);
        return sidecar;
    }

    private void write(String key) {
        try (OutputStream out = storageService.getOutputStream(key)) {
            out.write("bytes".getBytes());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private StoredFile reload(StoredFile file) {
        return fileRepository.findById(file.id).orElseThrow();
    }

    /** Commits a write on its own connection, or leaves it waiting if the lock is taken. */
    private void writeFromAnotherConnection(StoredFile file) {
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
            if (!canWrite(file)) {
                throw new IllegalStateException("write lock is taken");
            }
        });
        writers.add(writer);
        try {
            writer.exceptionally(e -> null).get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            fail("writer neither finished nor timed out");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private boolean canWrite(StoredFile file) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement update = connection.prepareStatement("UPDATE upload SET description = 'w' WHERE uuid = ?")) {
            update.setString(1, file.uuid);
            update.executeUpdate();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private void whileAnotherConnectionHoldsTheWriteLock(Runnable action) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            try {
                action.run();
            } finally {
                statement.execute("ROLLBACK");
            }
        }
    }

    private static void runIgnoringFailure(Runnable job) {
        try {
            job.run();
        } catch (RuntimeException expected) {
            // The scheduler only logs a failed run; the state it leaves behind is what matters.
        }
    }

    private void assertPooledConnectionsAreInAutoCommit() throws SQLException {
        List<Connection> borrowed = new ArrayList<>();
        try {
            for (int i = 0; i < 10; i++) {
                Connection connection = dataSource.getConnection();
                borrowed.add(connection);
                assertTrue(connection.unwrap(SQLiteConnection.class).getAutoCommit());
            }
        } finally {
            for (Connection connection : borrowed) {
                connection.close();
            }
        }
    }
}
