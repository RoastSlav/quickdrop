package org.rostislav.quickdrop.service;

import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Handles re-encryption of file sidecars for share links in a background thread pool.
 *
 * <p>On completion, flips {@link org.rostislav.quickdrop.entity.UploadShareLink#sidecarReady}
 * to {@code true}, or deletes the sidecar if the link was removed in the meantime. On failure,
 * deletes the token.
 */
@Service
public class ShareEncryptionService {
    private static final Logger logger = LoggerFactory.getLogger(ShareEncryptionService.class);

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            1, 4,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(50),
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    private final EncryptionService encryptionService;
    private final StorageService storageService;

    public ShareEncryptionService(EncryptionService encryptionService,
                                  StorageService storageService) {
        this.encryptionService = encryptionService;
        this.storageService = storageService;
    }

    /**
     * Submits a background task that decrypts the original file and re-encrypts it
     * into a sidecar at {@code {storagePath}/{uuid}-share-{token}}.
     *
     * <p>On success: calls {@link ShortLinkRepository#markSidecarReady(Long)}, deleting the
     * sidecar if no link is left to mark.
     * On failure: removes any partial sidecar file and calls
     * {@link ShortLinkRepository#deleteByIdTransactional(Long)}.
     *
     * @param uuid          the file UUID (used to locate the AES-encrypted original)
     * @param token         the share token string (used to name the sidecar)
     * @param shareKey      the plaintext share key used to encrypt the sidecar
     * @param plainPassword the plaintext file password used to decrypt the original
     * @param tokenId       the persisted token's database id
     * @param repo          the repository used to mark ready or delete the token
     */
    public void encryptSidecarAsync(String uuid, String token, String shareKey,
                                    String plainPassword, Long tokenId,
                                    ShortLinkRepository repo) {
        String sidecarKey = uuid + "-share-" + token;
        executor.submit(() -> {
            try {
                try (InputStream rawIn = storageService.getInputStream(uuid);
                     InputStream decIn = encryptionService.getDecryptedInputStream(rawIn, plainPassword);
                     OutputStream sidecarOut = storageService.getOutputStream(sidecarKey);
                     OutputStream encOut = encryptionService.getEncryptedOutputStream(sidecarOut, shareKey)) {
                    decIn.transferTo(encOut);
                }
                if (repo.markSidecarReady(tokenId) == 0) {
                    logger.info("Share link removed during encryption, deleting sidecar for token: {}", token);
                    storageService.delete(sidecarKey);
                } else {
                    logger.info("Background sidecar encryption complete for token: {}", token);
                }
            } catch (Throwable e) {
                // Errors too: the executor would swallow them and leave the link unready for good
                logger.error("Background sidecar encryption failed for token {}", token, e);
                try {
                    storageService.delete(sidecarKey);
                } finally {
                    repo.deleteByIdTransactional(tokenId);
                }
            }
        });
    }
}
