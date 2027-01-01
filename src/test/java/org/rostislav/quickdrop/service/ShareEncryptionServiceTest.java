package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.repository.FileRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.rostislav.quickdrop.support.QuickdropIntegrationTest;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Tests {@link ShareEncryptionService}'s background sidecar re-encryption: successful
 * generation + key verification, and the failure/cleanup path when the source
 * decryption password is wrong.
 */
class ShareEncryptionServiceTest extends QuickdropIntegrationTest {

    @Autowired
    private ShareEncryptionService shareEncryptionService;
    @Autowired
    private EncryptionService encryptionService;
    @Autowired
    private StorageService storageService;
    @Autowired
    private ShortLinkRepository shareTokenRepository;
    @Autowired
    private FileRepository fileRepository;

    @Autowired
    private ShortLinkService shortLinkService;
    @Autowired
    private FileLifecycleService fileLifecycleService;

    private StoredFile persistEncryptedFile(String plaintext, String password) throws Exception {
        StoredFile file = new StoredFile();
        file.uuid = UUID.randomUUID().toString();
        file.name = "secret.bin";
        file.size = plaintext.length();
        file.encrypted = true;
        fileRepository.save(file);
        try (var out = encryptionService.getEncryptedOutputStream(storageService.getOutputStream(file.uuid), password)) {
            out.write(plaintext.getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    @Test
    @Timeout(15)
    void sidecarIsGeneratedAndDecryptableWithTheShareKey() throws Exception {
        StoredFile file = persistEncryptedFile("top secret payload", "file-password");
        UploadShareLink token = new UploadShareLink("shr01", file, null, null);
        token.sidecarReady = false;
        shareTokenRepository.save(token);
        String shareKey = "share-key-123";
        String sidecarKey = file.uuid + "-share-" + token.code;

        shareEncryptionService.encryptSidecarAsync(file.uuid, token.code, shareKey, "file-password",
                token.getId(), shareTokenRepository);

        assertTrue(pollUntilSidecarReady(token.getId()), "sidecar encryption should complete within the timeout");
        assertTrue(storageService.exists(sidecarKey));

        try (InputStream decrypted = encryptionService.getDecryptedInputStream(storageService.getInputStream(sidecarKey), shareKey)) {
            String content = new String(decrypted.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals("top secret payload", content);
        }
    }

    @Test
    @Timeout(15)
    void sidecarRejectsTheWrongShareKey() throws Exception {
        StoredFile file = persistEncryptedFile("another payload", "file-password-2");
        UploadShareLink token = new UploadShareLink("shr02", file, null, null);
        token.sidecarReady = false;
        shareTokenRepository.save(token);
        String correctShareKey = "correct-share-key";
        String sidecarKey = file.uuid + "-share-" + token.code;

        shareEncryptionService.encryptSidecarAsync(file.uuid, token.code, correctShareKey, "file-password-2",
                token.getId(), shareTokenRepository);
        assertTrue(pollUntilSidecarReady(token.getId()));

        Exception ex = assertThrows(Exception.class, () -> {
            try (InputStream decrypted = encryptionService.getDecryptedInputStream(
                    storageService.getInputStream(sidecarKey), "totally-wrong-key")) {
                decrypted.readAllBytes();
            }
        });
        assertNotNull(ex);
    }

    @Test
    @Timeout(15)
    void failedSourceDecryptionDeletesTheTokenAndAnyPartialSidecar() throws Exception {
        StoredFile file = persistEncryptedFile("payload", "real-password");
        UploadShareLink token = new UploadShareLink("shr03", file, null, null);
        token.sidecarReady = false;
        shareTokenRepository.save(token);
        Long tokenId = token.getId();
        String sidecarKey = file.uuid + "-share-" + token.code;

        // Wrong plainPassword means decrypting the *original* file fails inside the
        // background task -- the token should be removed rather than left dangling
        // with sidecarReady stuck at false forever.
        shareEncryptionService.encryptSidecarAsync(file.uuid, token.code, "some-share-key",
                "wrong-original-password", tokenId, shareTokenRepository);

        long deadline = System.currentTimeMillis() + 5000;
        boolean deleted = false;
        while (System.currentTimeMillis() < deadline) {
            if (shareTokenRepository.findById(tokenId).isEmpty()) {
                deleted = true;
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(deleted, "a token whose sidecar encryption failed must be deleted, not left half-ready");
        assertFalse(storageService.exists(sidecarKey), "no partial sidecar should be left behind on failure");
    }

    @Test
    @Timeout(15)
    void revokingALinkWhileItsSidecarIsWrittenLeavesNoSidecar() throws Exception {
        StoredFile file = persistEncryptedFile("payload", "file-password");
        UploadShareLink token = persistPendingLink("shr04", file);

        assertSidecarRemovedWhen(file, token, () -> shortLinkService.revokeUploadLink(token.getId()));
    }

    @Test
    @Timeout(15)
    void deletingAFileWhileItsSidecarIsWrittenLeavesNoSidecar() throws Exception {
        StoredFile file = persistEncryptedFile("payload", "file-password");
        UploadShareLink token = persistPendingLink("shr05", file);

        assertSidecarRemovedWhen(file, token,
                () -> fileLifecycleService.deleteFileFromDatabaseAndFileSystem(file.uuid, "127.0.0.1", "test"));

        assertTrue(shareTokenRepository.findUploadLinkById(token.getId()).isEmpty());
    }

    @Test
    @Timeout(15)
    void anErrorDuringEncryptionDeletesTheLinkAndThePartialSidecar() throws Exception {
        StoredFile file = persistEncryptedFile("payload", "file-password");
        UploadShareLink token = persistPendingLink("shr06", file);
        String sidecarKey = file.uuid + "-share-" + token.code;
        StorageService failing = mock(StorageService.class, delegatesTo(storageService));
        doAnswer(invocation -> {
            storageService.getOutputStream(sidecarKey).close();
            throw new StackOverflowError("simulated");
        }).when(failing).getOutputStream(sidecarKey);

        new ShareEncryptionService(encryptionService, failing).encryptSidecarAsync(file.uuid, token.code,
                "share-key", "file-password", token.getId(), shareTokenRepository);

        await(() -> shareTokenRepository.findById(token.getId()).isEmpty() && !storageService.exists(sidecarKey),
                "link and partial sidecar should be removed after an Error");
    }

    private UploadShareLink persistPendingLink(String code, StoredFile file) {
        UploadShareLink token = new UploadShareLink(code, file, null, null);
        token.shareKeyHash = "hash";
        token.sidecarReady = false;
        return shareTokenRepository.save(token);
    }

    /** Runs {@code action} after encryption has started and before the sidecar is committed. */
    private void assertSidecarRemovedWhen(StoredFile file, UploadShareLink token, Runnable action) throws Exception {
        String sidecarKey = file.uuid + "-share-" + token.code;
        CountDownLatch written = new CountDownLatch(1);
        StorageService interrupting = mock(StorageService.class, delegatesTo(storageService));
        doAnswer(invocation -> {
            action.run();
            return new FilterOutputStream(storageService.getOutputStream(sidecarKey)) {
                @Override
                public void close() throws IOException {
                    super.close();
                    written.countDown();
                }
            };
        }).when(interrupting).getOutputStream(sidecarKey);

        new ShareEncryptionService(encryptionService, interrupting).encryptSidecarAsync(file.uuid, token.code,
                "share-key", "file-password", token.getId(), shareTokenRepository);

        assertTrue(written.await(5, TimeUnit.SECONDS), "sidecar should have been written");
        await(() -> !storageService.exists(sidecarKey), "sidecar of a removed link should be deleted");
    }

    private void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    private boolean pollUntilSidecarReady(Long tokenId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            boolean ready = shareTokenRepository.findUploadLinkById(tokenId).map(t -> t.sidecarReady).orElse(false);
            if (ready) return true;
            Thread.sleep(50);
        }
        return false;
    }
}
