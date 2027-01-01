package org.rostislav.quickdrop.service;

import jakarta.servlet.http.HttpServletRequest;
import org.rostislav.quickdrop.entity.ActivityLog;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.repository.ActivityLogRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.rostislav.quickdrop.util.FileUtils.*;

/**
 * Streams file content to the browser — direct downloads, in-browser previews, and
 * share-token downloads.
 *
 * <p>Handles both plaintext and AES-encrypted files, SVG rasterization for preview,
 * and share-token lifecycle (download counter decrement, expiry, sidecar cleanup).
 */
@Service
public class FileDownloadService {
    private static final Logger logger = LoggerFactory.getLogger(FileDownloadService.class);

    private final UploadRepository uploadRepository;
    private final ApplicationSettingsService applicationSettingsService;
    private final EncryptionService encryptionService;
    private final SvgRasterizationService svgRasterizationService;
    private final ShortLinkRepository shortLinkRepository;
    private final ActivityLogRepository activityLogRepository;
    private final NotificationService notificationService;
    private final FileQueryService fileQueryService;
    private final StorageService storageService;
    private final StorageHealthService storageHealthService;

    public FileDownloadService(UploadRepository uploadRepository,
                               ApplicationSettingsService applicationSettingsService,
                               EncryptionService encryptionService,
                               SvgRasterizationService svgRasterizationService,
                               ShortLinkRepository shortLinkRepository,
                               ActivityLogRepository activityLogRepository,
                               NotificationService notificationService,
                               FileQueryService fileQueryService,
                               StorageService storageService,
                               StorageHealthService storageHealthService) {
        this.uploadRepository = uploadRepository;
        this.applicationSettingsService = applicationSettingsService;
        this.encryptionService = encryptionService;
        this.svgRasterizationService = svgRasterizationService;
        this.shortLinkRepository = shortLinkRepository;
        this.activityLogRepository = activityLogRepository;
        this.notificationService = notificationService;
        this.fileQueryService = fileQueryService;
        this.storageService = storageService;
        this.storageHealthService = storageHealthService;
    }

    /**
     * Streams the file identified by {@code uuid} as a browser download attachment.
     *
     * <p>For encrypted files the password is retrieved from the caller's file-session token.
     * Returns 404 for unknown or soft-deleted files; 500 if decryption fails.
     */
    public ResponseEntity<StreamingResponseBody> downloadFile(String uuid, HttpServletRequest request) {
        if (storageHealthService.isStorageDown()) {
            logger.info("Download rejected: storage backend is unreachable (file={})", uuid);
            return ResponseEntity.status(503).build();
        }
        Upload fileEntity = uploadRepository.findByUUID(uuid).orElse(null);
        if (fileEntity == null) {
            logger.info("File not found: {}", uuid);
            return ResponseEntity.notFound().build();
        }
        if (fileEntity.deleted) {
            logger.info("Download attempted for soft-deleted file: {}", uuid);
            return ResponseEntity.notFound().build();
        }
        if (HttpMethod.HEAD.matches(request.getMethod())) {
            return storageService.exists(fileEntity.uuid)
                    ? downloadHeaders(fileEntity).build()
                    : ResponseEntity.notFound().build();
        }

        String password = fileQueryService.getFilePasswordFromSessionToken(request);

        InputStream inputStream;
        try {
            InputStream raw = storageService.getInputStream(fileEntity.uuid);
            if (fileEntity.encrypted) {
                inputStream = encryptionService.getDecryptedInputStream(raw, password);
            } else {
                inputStream = raw;
            }
        } catch (Exception e) {
            logger.error("Error opening file {}: {}", fileEntity.uuid, e.getMessage());
            return ResponseEntity.status(fileEntity.encrypted
                    ? HttpStatus.INTERNAL_SERVER_ERROR
                    : HttpStatus.NOT_FOUND).build();
        }

        return createFileDownloadResponse(inputStream, fileEntity, request);
    }

    /**
     * Streams the file identified by {@code uuid} for in-browser preview.
     *
     * <p>SVG files are rasterized to PNG before streaming. Returns 428 (Precondition Required)
     * when the file exceeds the configured preview size limit unless {@code manualOverride}
     * is {@code true}. Strict security headers are applied to prevent the browser from
     * executing embedded scripts in the streamed content.
     *
     * @param manualOverride when {@code true}, bypasses the file-size preview limit
     */
    public ResponseEntity<StreamingResponseBody> previewFile(String uuid, HttpServletRequest request, boolean manualOverride) {
        if (storageHealthService.isStorageDown()) {
            return ResponseEntity.status(503).build();
        }
        Upload fileEntity = uploadRepository.findByUUID(uuid).orElse(null);
        if (fileEntity == null) {
            return ResponseEntity.notFound().build();
        }
        if (fileEntity.deleted) {
            return ResponseEntity.notFound().build();
        }

        if (!applicationSettingsService.isPreviewEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        boolean isImage = isPreviewableImage(fileEntity);
        boolean isText = isPreviewableText(fileEntity);
        boolean isPdf = isPreviewablePdf(fileEntity);
        if (!isImage && !isText && !isPdf) {
            return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).build();
        }

        if (fileEntity.size > applicationSettingsService.getMaxPreviewSizeBytes() && !manualOverride) {
            return ResponseEntity.status(HttpStatus.PRECONDITION_REQUIRED).build();
        }

        String password = fileQueryService.getFilePasswordFromSessionToken(request);

        InputStream inputStream;
        try {
            InputStream raw = storageService.getInputStream(fileEntity.uuid);
            if (fileEntity.encrypted) {
                inputStream = encryptionService.getDecryptedInputStream(raw, password);
            } else {
                inputStream = raw;
            }
        } catch (Exception e) {
            logger.error("Error preparing preview for file {}: {}", uuid, e.getMessage());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        String contentType = guessContentType(fileEntity.name, isImage, isText, isPdf);
        String previewFileName = fileEntity.name;

        if (isSvgFile(fileEntity.name)) {
            try {
                byte[] pngPreview = svgRasterizationService.rasterizeToPng(inputStream);
                inputStream = new ByteArrayInputStream(pngPreview);
                contentType = "image/png";
                previewFileName = fileEntity.name + ".png";
            } catch (IOException e) {
                logger.warn("Failed to rasterize SVG preview for file {}: {}", uuid, e.getMessage());
                return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).build();
            }
        }

        StreamingResponseBody body = getStreamingResponseBody(inputStream);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(previewFileName, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .header("X-Content-Type-Options", "nosniff")
                .header("X-Frame-Options", "DENY")
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", "default-src 'none'; script-src 'none'; object-src 'none'; frame-ancestors 'none'; sandbox")
                .header("Pragma", "no-cache")
                .header("Expires", "0")
                .body(body);
    }

    /**
     * Returns a {@link StreamingResponseBody} that streams the file for the given share token,
     * then decrements its download counter (or deletes it when exhausted).
     *
     * <p>For password-encrypted shares the re-encrypted sidecar is read using the per-share
     * key from the HTTP session. If the sidecar is missing, the broken token is deleted and
     * {@code null} is returned; if storage cannot be checked, the token is kept. Evicts
     * {@code adminFiles} and {@code analytics} caches so dashboards reflect the updated
     * download count.
     *
     * @return the streaming body, or {@code null} if the token is invalid or the file cannot be served
     */
    @CacheEvict(value = {"adminFiles", "analytics"}, allEntries = true)
    public StreamingResponseBody streamFileByShareToken(UploadShareLink shareTokenEntity, HttpServletRequest request) {
        if (storageHealthService.isStorageDown()) {
            logger.info("Share download rejected: storage backend is unreachable");
            return null;
        }
        if (!validateShareToken(shareTokenEntity)) {
            return null;
        }

        Upload upload = shareTokenEntity.upload;
        String sidecarKey = null;
        String shareKey = null;
        String plainKey = null;

        if (shareTokenEntity.shareKeyHash != null) {
            sidecarKey = upload.uuid + "-share-" + shareTokenEntity.code;
            try {
                if (!storageService.exists(sidecarKey)) {
                    logger.warn("Sidecar missing for token {}, deleting broken token", shareTokenEntity.code);
                    shortLinkRepository.deleteByIdTransactional(shareTokenEntity.getId());
                    return null;
                }
            } catch (UncheckedIOException e) {
                logger.warn("Share download rejected, cannot check sidecar for token {}", shareTokenEntity.code, e);
                return null;
            }
            // Enforce key auth server-side BEFORE claiming a download slot so an
            // unauthenticated caller without the share key cannot exhaust remainingUses.
            shareKey = (String) request.getSession().getAttribute("share-key-" + shareTokenEntity.code);
            if (shareKey == null) {
                logger.warn("Share download blocked: no session key for token {}", shareTokenEntity.code);
                return null;
            }
        } else {
            // Legacy "-decrypted" sidecar (local storage only); fall back to the main file
            String legacyKey = upload.uuid + "-decrypted";
            try {
                plainKey = storageService.exists(legacyKey) ? legacyKey : upload.uuid;
            } catch (UncheckedIOException e) {
                logger.warn("Share download rejected, cannot check storage for token {}", shareTokenEntity.code, e);
                return null;
            }
        }

        // Atomically claim a download slot BEFORE streaming any bytes. This is the actual
        // admission decision for limited-download tokens — without it, two concurrent
        // requests both pass the SELECT-based validateShareToken() check above and both
        // stream the full file, since the counter was previously only decremented in a
        // finally block after streaming already completed (a TOCTOU race).
        if (shareTokenEntity.remainingUses != null) {
            int claimed = shortLinkRepository.decrementDownloadCount(shareTokenEntity.getId());
            if (claimed == 0) {
                // Exhausted by a concurrent request between validateShareToken() and here.
                return null;
            }
        }

        if (shareTokenEntity.shareKeyHash != null) {
            final String encryptedSidecarKey = sidecarKey;
            final String validatedShareKey = shareKey;
            logHistory(upload, request, EventType.SHARE_DOWNLOAD);
            return outputStream -> {
                try {
                    InputStream raw = storageService.getInputStream(encryptedSidecarKey);
                    try (InputStream decIn = encryptionService.getDecryptedInputStream(raw, validatedShareKey)) {
                        byte[] buffer = new byte[8192];
                        int bytesRead;
                        while ((bytesRead = decIn.read(buffer)) != -1) {
                            outputStream.write(buffer, 0, bytesRead);
                        }
                        outputStream.flush();
                    }
                } catch (Exception e) {
                    // Same reasoning as createFileDownloadResponse: decryption is lazy (see
                    // EncryptionService), so a wrong/corrupted share key can fail mid-stream,
                    // after the response is already committed. Log server-side, never let the
                    // detail reach the client.
                    logger.warn("Error streaming share sidecar {}: {}", encryptedSidecarKey, e.getMessage());
                } finally {
                    updateShareTokenAfterDownload(shareTokenEntity, upload);
                }
            };
        } else {
            logHistory(upload, request, EventType.SHARE_DOWNLOAD);
            final String streamKey = plainKey;
            return outputStream -> {
                try (InputStream in = storageService.getInputStream(streamKey)) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = in.read(buffer)) != -1) {
                        outputStream.write(buffer, 0, bytesRead);
                    }
                    outputStream.flush();
                } finally {
                    updateShareTokenAfterDownload(shareTokenEntity, upload);
                }
            };
        }
    }

    /**
     * Whether {@link #streamFileByShareToken} would serve this request, without claiming a
     * download, logging or notifying. Used to answer {@code HEAD}.
     */
    public boolean isShareDownloadAvailable(UploadShareLink shareTokenEntity, HttpServletRequest request) {
        if (storageHealthService.isStorageDown() || !validateShareToken(shareTokenEntity)) {
            return false;
        }
        if (shareTokenEntity.shareKeyHash == null) {
            return true;
        }
        return storageService.exists(shareTokenEntity.upload.uuid + "-share-" + shareTokenEntity.code)
                && request.getSession().getAttribute("share-key-" + shareTokenEntity.code) != null;
    }

    /**
     * Deletes the re-encrypted sidecar file for {@code token}, if one exists.
     *
     * <p>No-op for tokens without a {@code shareKeyHash} — unencrypted shares have no sidecar.
     * Called on token expiry, revocation, or download exhaustion.
     */
    public void deleteShareSidecar(UploadShareLink token) {
        if (token.shareKeyHash == null || token.upload == null) return;
        String sidecarKey = token.upload.uuid + "-share-" + token.code;
        if (!storageService.delete(sidecarKey)) {
            logger.warn("Failed to delete share sidecar: {}", sidecarKey);
        } else {
            logger.info("Deleted share sidecar: {}", sidecarKey);
        }
    }

    private ResponseEntity<StreamingResponseBody> createFileDownloadResponse(InputStream inputStream, Upload upload, HttpServletRequest request) {
        logger.info("Sending file: {}", upload);
        // Log inside the finally block so it's recorded after the transfer completes, not before.
        StreamingResponseBody responseBody = outputStream -> {
            try {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
                outputStream.flush();
            } catch (Exception e) {
                // Wrong password, a corrupted/tampered ciphertext, and a genuine storage I/O
                // error all surface here identically -- for an encrypted file, decryption is
                // lazy (see EncryptionService), so this can fail mid-stream, after some bytes
                // may already be sent and the response already committed; the status/body
                // can't change at that point regardless, so the only thing left to control is
                // that no exception detail reaches the client. Log server-side and stop.
                logger.warn("Error streaming file {}: {}", upload.uuid, e.getMessage());
            } finally {
                try {
                    inputStream.close();
                } catch (IOException ignored) {
                }
                logHistory(upload, request, EventType.DOWNLOAD);
            }
        };

        return downloadHeaders(upload).body(responseBody);
    }

    private ResponseEntity.BodyBuilder downloadHeaders(Upload upload) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(upload.name, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(upload.size))
                .header("X-Accel-Buffering", "no");
    }

    private void updateShareTokenAfterDownload(UploadShareLink shareTokenEntity, Upload upload) {
        // The download slot itself is claimed atomically BEFORE streaming, in
        // streamFileByShareToken() -- this method now only handles post-stream cleanup:
        // deleting the token/sidecar once it's exhausted or expired. Re-fetch so the
        // cleanup decision is based on the DB-authoritative value (the pre-stream claim
        // may have just decremented it).
        if (shareTokenEntity.remainingUses != null) {
            shareTokenEntity = shortLinkRepository.findUploadLinkById(shareTokenEntity.getId())
                    .orElse(shareTokenEntity);
        }
        if (!validateShareToken(shareTokenEntity)) {
            deleteShareSidecar(shareTokenEntity);
            shortLinkRepository.deleteByIdTransactional(shareTokenEntity.getId());
        }
        logger.info("Share token updated. Upload streamed successfully: {}", upload.name);
    }

    private boolean isSvgFile(String fileName) {
        return fileName != null && fileName.toLowerCase(Locale.ROOT).endsWith(".svg");
    }

    private void logHistory(Upload upload, HttpServletRequest request, EventType eventType) {
        var info = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        activityLogRepository.save(new ActivityLog(upload, eventType, info.ipAddress(), info.userAgent()));
        notificationService.notifyFileAction(upload, eventType);
    }
}
