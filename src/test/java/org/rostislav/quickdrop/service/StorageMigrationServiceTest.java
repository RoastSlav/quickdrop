package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Plain Mockito unit tests for {@link StorageMigrationService}. All five backend
 * services are concrete classes with non-trivial constructors (AWS/Azure/SFTP/WebDAV
 * clients), but Mockito.mock() never invokes the real constructor, so mocking them
 * directly avoids needing real cloud credentials or Docker/Testcontainers -- per the
 * test-plan instruction to mock cloud SDKs at their client boundary rather than skip
 * this service entirely.
 */
@ExtendWith(MockitoExtension.class)
class StorageMigrationServiceTest {

    @Mock
    private UploadRepository uploadRepository;
    @Mock
    private ShortLinkRepository shareTokenRepository;
    @Mock
    private ActivityRetentionService activityRetentionService;
    @Mock
    private LocalStorageService localStorage;
    @Mock
    private S3StorageService s3Storage;
    @Mock
    private AzureBlobStorageService azureStorage;
    @Mock
    private SftpStorageService sftpStorage;
    @Mock
    private WebDavStorageService webDavStorage;

    private StorageMigrationService newService() {
        return newService(localStorage);
    }

    private StorageMigrationService newService(LocalStorageService local) {
        return new StorageMigrationService(uploadRepository, shareTokenRepository,
                activityRetentionService, local, s3Storage, azureStorage, sftpStorage, webDavStorage);
    }

    private static StorageMigrationService.MigrationState awaitTerminal(StorageMigrationService service) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        StorageMigrationService.MigrationState state = service.getState();
        while (state.status() == StorageMigrationService.MigrationStatus.RUNNING
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            state = service.getState();
        }
        return state;
    }

    @Test
    void countObjectsSumsUploadUuidsAndShareSidecarKeys() {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1", "u2"));
        when(shareTokenRepository.findShareSidecarKeys()).thenReturn(List.of("u1-share-abcde"));

        StorageMigrationService service = newService();

        assertEquals(3, service.countObjects());
    }

    @Test
    void getStateIsIdleBeforeAnyMigrationStarts() {
        StorageMigrationService service = newService();
        StorageMigrationService.MigrationState state = service.getState();
        assertEquals(StorageMigrationService.MigrationStatus.IDLE, state.status());
        assertEquals(0, state.total());
        assertEquals(0, state.migrated());
        assertEquals(0, state.failed());
        assertTrue(state.errors().isEmpty());
    }

    @Test
    @Timeout(10)
    void startRejectsConcurrentMigration() throws Exception {
        CountDownLatch releaseLatch = new CountDownLatch(1);
        // Block inside buildKeyList() so the background task stays RUNNING until we
        // explicitly release it -- makes the "already running" race deterministic.
        when(uploadRepository.findAllActiveUuids()).thenAnswer(inv -> {
            releaseLatch.await(5, TimeUnit.SECONDS);
            return List.of();
        });
        when(shareTokenRepository.findShareSidecarKeys()).thenReturn(List.of());

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));

        assertThrows(IllegalStateException.class, () ->
                service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3)));

        releaseLatch.countDown();
        awaitTerminal(service);
    }

    @Test
    @Timeout(10)
    void successfulMigrationCopiesEveryKeyAndReportsCompleted() throws Exception {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1", "u2"));
        when(shareTokenRepository.findShareSidecarKeys()).thenReturn(List.of());
        when(localStorage.getInputStream(anyString())).thenAnswer(inv -> new ByteArrayInputStream("data".getBytes()));
        when(s3Storage.getOutputStream(anyString())).thenAnswer(inv -> new ByteArrayOutputStream());

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));

        StorageMigrationService.MigrationState finalState = awaitTerminal(service);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED, finalState.status());
        assertEquals(2, finalState.total());
        assertEquals(2, finalState.migrated());
        assertEquals(0, finalState.failed());
        verify(localStorage).getInputStream("u1");
        verify(localStorage).getInputStream("u2");
    }

    @Test
    @Timeout(10)
    void sameSourceAndDestinationIsRejectedAndLeavesFilesIntact(@TempDir Path root) throws Exception {
        LocalStorageService local = new LocalStorageService(root::toString);
        Files.writeString(root.resolve("u1"), "content");
        lenient().when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1"));
        StorageMigrationService service = newService(local);

        assertThrows(IllegalArgumentException.class, () ->
                service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.LOCAL)));

        awaitTerminal(service);
        assertEquals("content", Files.readString(root.resolve("u1")));
        assertEquals(StorageMigrationService.MigrationStatus.IDLE, service.getState().status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void unreadableSourceIsReportedAsFailure(boolean existsThrows) throws Exception {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1"));
        if (existsThrows) {
            lenient().when(sftpStorage.exists("u1")).thenThrow(new IllegalStateException("host unreachable"));
        } else {
            lenient().when(sftpStorage.exists("u1")).thenReturn(false);
        }
        when(sftpStorage.getInputStream("u1")).thenThrow(new IOException("host unreachable"));

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.SFTP, StorageBackend.S3));
        StorageMigrationService.MigrationState state = awaitTerminal(service);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED_WITH_ERRORS, state.status());
        assertEquals(1, state.total());
        assertEquals(1, state.failed());
        assertTrue(state.errors().get(0).contains("u1"));
        verify(s3Storage, never()).getOutputStream(anyString());
        verify(s3Storage, never()).delete(anyString());
    }

    @Test
    @Timeout(10)
    void keysAddedWhileRunningAreCopied() throws Exception {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1"), List.of("u1", "u2"));
        lenient().when(localStorage.exists(anyString())).thenReturn(true);
        when(localStorage.getInputStream(anyString())).thenAnswer(inv -> new ByteArrayInputStream("data".getBytes()));
        when(s3Storage.getOutputStream(anyString())).thenAnswer(inv -> new ByteArrayOutputStream());

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));
        StorageMigrationService.MigrationState state = awaitTerminal(service);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED, state.status());
        assertEquals(2, state.total());
        assertEquals(2, state.migrated());
        verify(localStorage, times(1)).getInputStream("u1");
        verify(s3Storage).getOutputStream("u2");
    }

    @Test
    @Timeout(10)
    void keyDeletedWhileRunningIsNotAFailure() throws Exception {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1"), List.of());
        lenient().when(localStorage.exists("u1")).thenReturn(false);
        lenient().when(localStorage.getInputStream("u1")).thenThrow(new IOException("no such file"));

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));
        StorageMigrationService.MigrationState state = awaitTerminal(service);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED, state.status());
        assertEquals(0, state.total());
        assertEquals(0, state.failed());
        assertTrue(state.errors().isEmpty());
    }

    @Test
    @Timeout(10)
    void interruptedCopyLeavesNoPartialObjectOnDestination(@TempDir Path root) throws Exception {
        LocalStorageService local = new LocalStorageService(root::toString);
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("u1"));
        lenient().when(s3Storage.exists("u1")).thenReturn(true);
        InputStream broken = new SequenceInputStream(new ByteArrayInputStream("half".getBytes()), new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        });
        when(s3Storage.getInputStream("u1")).thenReturn(broken);

        StorageMigrationService service = newService(local);
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.S3, StorageBackend.LOCAL));
        StorageMigrationService.MigrationState state = awaitTerminal(service);

        assertEquals(1, state.failed());
        assertFalse(Files.exists(root.resolve("u1")));
    }

    @Test
    @Timeout(10)
    void copyFailureIsRecordedAndStatusReflectsPartialFailure() throws Exception {
        when(uploadRepository.findAllActiveUuids()).thenReturn(List.of("bad-uuid"));
        when(shareTokenRepository.findShareSidecarKeys()).thenReturn(List.of());
        when(localStorage.getInputStream("bad-uuid")).thenThrow(new IOException("disk read error"));

        StorageMigrationService service = newService();
        service.start(new StorageMigrationService.MigrationDirection(StorageBackend.LOCAL, StorageBackend.S3));

        StorageMigrationService.MigrationState finalState = awaitTerminal(service);

        assertEquals(StorageMigrationService.MigrationStatus.COMPLETED_WITH_ERRORS, finalState.status());
        assertEquals(1, finalState.total());
        assertEquals(0, finalState.migrated());
        assertEquals(1, finalState.failed());
        assertFalse(finalState.errors().isEmpty());
        assertTrue(finalState.errors().get(0).contains("bad-uuid"));
    }
}
