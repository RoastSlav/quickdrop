package org.rostislav.quickdrop.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.ShortLinkResult;
import org.rostislav.quickdrop.model.UploadRequest;
import org.rostislav.quickdrop.service.*;
import org.rostislav.quickdrop.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.rostislav.quickdrop.util.FileUtils.validateShareToken;
import static org.springframework.http.ResponseEntity.ok;
import static org.rostislav.quickdrop.util.FileUtils.formatFileSize;

/**
 * REST API for file upload, share-link generation, and share-link downloads.
 *
 * <p>Three endpoints are exposed under {@code /api/file}:
 * <ul>
 *   <li>{@code POST /api/file/upload-chunk} — receives a single chunk of a
 *       multi-part chunked upload, delegates to {@link AsyncFileMergeService},
 *       and returns the saved {@link Upload} JSON on the last chunk.</li>
 *   <li>{@code POST /api/file/share/{uuid}} — generates a share token for a file
 *       and returns the share path immediately. For encrypted files the sidecar
 *       re-encryption is performed in the background by {@link org.rostislav.quickdrop.service.ShareEncryptionService};
 *       the response includes a {@code preparingMessage} flag (string {@code "true"})
 *       when the file exceeds 50 MB so the UI can inform the creator. Simplified
 *       and disabled share-link settings are enforced here.</li>
 *   <li>{@code GET /api/file/download/{token}} — streams a file identified by its
 *       share token. Returns 503 if the sidecar is not yet ready. Redirects (302) to
 *       {@code /share/{token}} when the token is invalid, exhausted, or the sidecar
 *       file is missing; the missing-sidecar path also deletes the broken token so the
 *       share page renders the invalid view on arrival. The download counter is
 *       decremented atomically by {@link FileDownloadService#streamFileByShareToken}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/file")
public class FileRestController {
    private static final Logger logger = LoggerFactory.getLogger(FileRestController.class);
    private static final String ERROR_KEY = "error";
    private static final String MESSAGE_KEY = "message";
    private static final JsonMapper OBJECT_MAPPER = JsonMapper.builder().build();
    /** Mirrors {@code AsyncFileMergeService}'s own check so a bad id yields 400, not 500. */
    private static final java.util.regex.Pattern SAFE_UPLOAD_ID =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private final FileQueryService fileQueryService;
    private final FileLifecycleService fileLifecycleService;
    private final FileDownloadService fileDownloadService;
    private final SessionService sessionService;
    private final AsyncFileMergeService asyncFileMergeService;
    private final ApplicationSettingsService applicationSettingsService;
    private final QrCodeService qrCodeService;
    private final MessageSource messageSource;

    public FileRestController(FileQueryService fileQueryService,
                              FileLifecycleService fileLifecycleService,
                              FileDownloadService fileDownloadService,
                              SessionService sessionService,
                              AsyncFileMergeService asyncFileMergeService,
                              ApplicationSettingsService applicationSettingsService,
                              QrCodeService qrCodeService,
                              MessageSource messageSource) {
        this.fileQueryService = fileQueryService;
        this.fileLifecycleService = fileLifecycleService;
        this.fileDownloadService = fileDownloadService;
        this.sessionService = sessionService;
        this.asyncFileMergeService = asyncFileMergeService;
        this.applicationSettingsService = applicationSettingsService;
        this.qrCodeService = qrCodeService;
        this.messageSource = messageSource;
    }

    private static boolean isLongerThan(String value, int maxLength) {
        return value != null && value.length() > maxLength;
    }

    private ResponseEntity<?> badRequest(String messageKey, Object... args) {
        return ResponseEntity.badRequest().body(Map.of(
                ERROR_KEY, messageSource.getMessage(messageKey, args, LocaleContextHolder.getLocale())));
    }

    /**
     * A manifest is client-supplied text that gets parsed and then stored verbatim in a TEXT
     * column, so its length has to be bounded here. A thousand files with long paths stays
     * comfortably under this.
     */
    private static final int MAX_MANIFEST_LENGTH = 1024 * 1024;

    // These are held in memory for as long as an upload is unfinished.
    private static final int MAX_NAME_LENGTH = 512;
    private static final int MAX_DESCRIPTION_LENGTH = 1000;

    private static String sanitizeArchiveManifest(String manifest, boolean isArchiveUpload) {
        if (!isArchiveUpload || manifest == null || manifest.isBlank()) {
            return null;
        }
        try {
            OBJECT_MAPPER.readTree(manifest);
        } catch (Exception e) {
            return null;
        }
        return manifest.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026");
    }

    @PostMapping("/upload-chunk")
    public ResponseEntity<?> handleChunkUpload(
            @RequestParam("file") MultipartFile file,
            @RequestParam("fileName") String fileName,
            @RequestParam("chunkNumber") int chunkNumber,
            @RequestParam("totalChunks") int totalChunks,
            @RequestParam(value = "fileSize", required = false) Long fileSize,
            @RequestParam(value = "description", required = false) String description,
            @RequestParam(value = "keepIndefinitely", defaultValue = "false") Boolean keepIndefinitely,
            @RequestParam(value = "password", required = false) String password,
            @RequestParam(value = "hidden", defaultValue = "false") Boolean hidden,
            @RequestParam(value = "archiveUpload", defaultValue = "false") Boolean archiveUpload,
            @RequestParam(value = "archiveName", required = false) String archiveName,
            @RequestParam(value = "archiveManifest", required = false) String archiveManifest,
            @RequestParam(value = "uploadId", required = false) String uploadId,
            HttpServletRequest request) {

        boolean isAdmin = sessionService.hasValidAdminSession(request);
        if (!isAdmin && !applicationSettingsService.isUploadEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(ERROR_KEY, "File uploads are currently disabled."));
        }
        if (!isAdmin && applicationSettingsService.isUploadAdminOnly()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(ERROR_KEY, "Uploads are restricted to administrators."));
        }

        // Reject zero-byte uploads early: S3 multipart upload requires at least one byte,
        // and there is no value in storing an empty file regardless of backend.
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "Empty files cannot be uploaded."));
        }
        if (fileName == null || fileName.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "fileName is required."));
        }
        if (isLongerThan(fileName, MAX_NAME_LENGTH)) {
            return badRequest("validation.upload.fileNameTooLong", MAX_NAME_LENGTH);
        }
        if (isLongerThan(archiveName, MAX_NAME_LENGTH)) {
            return badRequest("validation.upload.archiveNameTooLong", MAX_NAME_LENGTH);
        }
        if (isLongerThan(description, MAX_DESCRIPTION_LENGTH)) {
            return badRequest("validation.upload.descriptionTooLong", MAX_DESCRIPTION_LENGTH);
        }
        // Fails an honest client at the first chunk instead of after staging the whole upload;
        // AsyncFileMergeService still measures what actually arrives, for the other kind.
        long maxFileSize = applicationSettingsService.getMaxFileSize();
        if (fileSize != null && fileSize > maxFileSize) {
            return ResponseEntity.badRequest().body(Map.of(
                    ERROR_KEY, "File exceeds the maximum size of " + formatFileSize(maxFileSize) + "."));
        }
        if (totalChunks <= 0) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "totalChunks must be greater than zero."));
        }
        if (totalChunks > AsyncFileMergeService.MAX_TOTAL_CHUNKS) {
            return badRequest("validation.upload.tooManyChunks", AsyncFileMergeService.MAX_TOTAL_CHUNKS);
        }
        if (chunkNumber < 0 || chunkNumber >= totalChunks) {
            return ResponseEntity.badRequest().body(Map.of(ERROR_KEY, "chunkNumber must be between 0 and totalChunks - 1."));
        }

        if (chunkNumber == 0) {
            logger.info("Upload started for file: {}", fileName);
        }

        try {
            logger.info("Submitting chunk {} of {} for file: {}", chunkNumber, totalChunks, fileName);

            boolean uploadPasswordEnabled = applicationSettingsService.isUploadPasswordEnabled();
            if (!uploadPasswordEnabled && password != null && !password.isBlank()) {
                return ResponseEntity.badRequest().body("{\"error\": \"Upload passwords are disabled\"}");
            }

            boolean hasPassword = password != null && !password.isBlank();
            if (hasPassword && FileUtils.isPasswordTooLong(password)) {
                return badRequest("validation.upload.passwordTooLong", FileUtils.MAX_PASSWORD_BYTES);
            }

            boolean adminSession = sessionService.hasValidAdminSession(request);
            boolean allowKeepIndefinitely = !applicationSettingsService.isKeepIndefinitelyAdminOnly() || adminSession;
            boolean keepIndefinitelyValue = allowKeepIndefinitely && Boolean.TRUE.equals(keepIndefinitely);
            boolean allowHideFromList = !applicationSettingsService.isHideFromListAdminOnly() || adminSession;
            boolean hiddenValue = allowHideFromList && Boolean.TRUE.equals(hidden);

            var requesterInfo = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
            String uploaderIp = requesterInfo.ipAddress();
            String uploaderUserAgent = requesterInfo.userAgent();

            String effectivePassword = uploadPasswordEnabled && hasPassword ? password : null;

            if (archiveManifest != null && archiveManifest.length() > MAX_MANIFEST_LENGTH) {
                return ResponseEntity.badRequest().body(Map.of(
                        ERROR_KEY, "Archive manifest exceeds " + MAX_MANIFEST_LENGTH + " characters."));
            }

            String safeManifest = sanitizeArchiveManifest(archiveManifest, Boolean.TRUE.equals(archiveUpload));
            if (safeManifest == null && archiveManifest != null) {
                return ResponseEntity.badRequest().body("{\"error\": \"Invalid folder manifest: must be a JSON array\"}");
            }

            // A missing uploadId falls back to a random UUID, safe only for single-chunk/legacy
            // clients since all chunks of one upload must share an id. Format-check a supplied
            // id here so a bad one is a 400, not a 500 from the service's filesystem-path guard.
            if (uploadId != null && !uploadId.isBlank() && !SAFE_UPLOAD_ID.matcher(uploadId).matches()) {
                return ResponseEntity.badRequest().body(Map.of(
                        ERROR_KEY, "uploadId must be 1-64 characters of letters, digits, '-' or '_'."));
            }
            String effectiveUploadId = (uploadId != null && !uploadId.isBlank())
                    ? uploadId
                    : UUID.randomUUID().toString();
            // Binds status/abort access to the session that sent this chunk, so guessing another
            // session's uploadId can't poll or abort it. Set on every chunk (idempotent), not
            // just chunk 0, since arrival order isn't guaranteed.
            request.getSession(true).setAttribute(uploadOwnerSessionAttribute(effectiveUploadId), Boolean.TRUE);

            UploadRequest fileUploadRequest = new UploadRequest(description, keepIndefinitelyValue, effectivePassword, hiddenValue, fileName, totalChunks, fileSize, uploaderIp, uploaderUserAgent, Boolean.TRUE.equals(archiveUpload), archiveName, safeManifest, false);
            fileUploadRequest.uploadId = effectiveUploadId;
            boolean isLastChunk = chunkNumber == totalChunks - 1;
            Upload upload = asyncFileMergeService.submitChunk(fileUploadRequest, file, chunkNumber, false);
            if (isLastChunk) {
                return ResponseEntity.accepted()
                        .body(Map.of("status", "processing", "uploadId", effectiveUploadId));
            }
            return ResponseEntity.ok(upload);
        } catch (UploadAbortedException e) {
            // Expected condition (client called upload-abort, or the task was TTL-evicted) --
            // not a server error, so it can't map to the same 500 as a genuine I/O failure below.
            logger.info("Chunk {} for file {} rejected: upload was aborted", chunkNumber, fileName);
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(ERROR_KEY, "This upload was aborted."));
        } catch (IOException e) {
            logger.error("Error processing chunk {} for file {}: {}", chunkNumber, fileName, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body("{\"error\": \"Error processing chunk\"}");
        }
    }

    @PostMapping("/upload-abort")
    public ResponseEntity<Void> abortChunkUpload(
            @RequestParam(value = "uploadId", required = false) String uploadId,
            HttpServletRequest request) {
        if (uploadId == null || uploadId.isBlank() || !ownsUpload(request, uploadId)) {
            return ResponseEntity.badRequest().build();
        }

        asyncFileMergeService.abortUpload(uploadId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/upload-status/{uploadId}")
    public ResponseEntity<AsyncFileMergeService.UploadProgress> getUploadStatus(@PathVariable String uploadId,
                                                                                HttpServletRequest request) {
        if (!ownsUpload(request, uploadId)) {
            // Same shape as a genuinely unknown id -- doesn't tell a caller who doesn't own
            // it whether the id is in use by someone else or not in use at all.
            return ResponseEntity.ok(new AsyncFileMergeService.UploadProgress("unknown", null, "Upload not found", null, null));
        }
        return ResponseEntity.ok(asyncFileMergeService.getUploadStatus(uploadId));
    }

    /** Session attribute name recording that the current session started chunk uploads for {@code uploadId}. */
    private static String uploadOwnerSessionAttribute(String uploadId) {
        return "upload-owner-" + uploadId;
    }

    /**
     * Whether the caller's own HTTP session was the one that submitted a chunk for
     * {@code uploadId} -- the only thing that binds this otherwise-unauthenticated,
     * caller-chosen id to a particular requester.
     */
    private boolean ownsUpload(HttpServletRequest request, String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return false;
        }
        HttpSession session = request.getSession(false);
        return session != null && Boolean.TRUE.equals(session.getAttribute(uploadOwnerSessionAttribute(uploadId)));
    }

    /**
     * Creates or returns a share token for the file identified by {@code uuid}.
     *
     * <p>The JSON response always contains {@code token}, {@code sharePath}, and
     * {@code preparingMessage}. {@code preparingMessage} is the string {@code "true"}
     * when the file is AES-encrypted, the sidecar has not yet finished encrypting in the
     * background, and the file is at least 50 MB (large enough that the delay is
     * noticeable). The frontend uses this flag to show a transient notice to the creator.
     *
     * @param numberOfDownloads optional download limit; {@code null} means unlimited
     * @return 200 with token/sharePath/preparingMessage, 400 on bad input, 403 when
     * share links are disabled or the file session is invalid
     */
    @PostMapping("/share/{uuid}")
    public ResponseEntity<Map<String, String>> generateShareableLink(@PathVariable String uuid,
                                                                     @RequestParam(value = "expirationDate", required = false) LocalDate expirationDate,
                                                                     @RequestParam(value = "nOfDownloads", required = false) Integer numberOfDownloads,
                                                                     HttpServletRequest request) {
        if (!applicationSettingsService.isShareLinksEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of(MESSAGE_KEY, "Share links are disabled."));
        }
        if (applicationSettingsService.isSimplifiedShareLinksEnabled()) {
            expirationDate = null;
            numberOfDownloads = null;
        }
        Upload fileEntity = fileQueryService.getFile(uuid).orElse(null);
        if (fileEntity == null || fileEntity.deleted) {
            return ResponseEntity.badRequest().body(Map.of(MESSAGE_KEY, "File not found."));
        }

        if (numberOfDownloads != null && numberOfDownloads < 0) {
            return ResponseEntity.badRequest()
                    .body(Map.of(MESSAGE_KEY, "Number of downloads cannot be negative."));
        }

        String sharePath;
        String tokenString;
        boolean preparingMessage = false;
        if (fileEntity.passwordHash != null && !fileEntity.passwordHash.isEmpty()) {
            String sessionToken = (String) request.getSession().getAttribute(SessionService.FILE_SESSION_TOKEN_ATTR);
            if (sessionToken == null || !sessionService.validateFileSessionToken(sessionToken, uuid)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .body(Map.of(MESSAGE_KEY, "Invalid file session."));
            }
            ShortLinkResult result = fileLifecycleService.generateShareToken(uuid, expirationDate, sessionToken, numberOfDownloads);
            tokenString = result.link().code;
            sharePath = FileUtils.getSharePath(tokenString);
            if (result.shareKey() != null) {
                // Use URL fragment so the key is never sent to the server in HTTP requests
                sharePath += "#key=" + URLEncoder.encode(result.shareKey(), StandardCharsets.UTF_8);
            }
            // Warn the creator only for large files; small files encrypt quickly in the background
            if (!result.link().sidecarReady && fileEntity.size >= 50L * 1024 * 1024) {
                preparingMessage = true;
            }
        } else {
            UploadShareLink token = fileLifecycleService.generateShareToken(uuid, expirationDate, numberOfDownloads);
            tokenString = token.code;
            sharePath = FileUtils.getSharePath(tokenString);
        }
        fileLifecycleService.logShareCreate(fileEntity, request);
        return ok(Map.of(
                "token", tokenString,
                "sharePath", sharePath,
                "preparingMessage", String.valueOf(preparingMessage)
        ));
    }

    /**
     * Returns an SVG QR code for a file's own page URL, used by the share panel when nothing
     * gates the file.
     *
     * <p>The URL is derived here from the uuid rather than accepted from the caller, so this
     * can't be used to render a QR for an arbitrary destination. Only publicly accessible
     * files are served: for a gated one it would answer for a page the caller can't open,
     * turning this into an existence oracle.
     *
     * @param size rendered width/height in pixels; clamped by {@link QrCodeService}
     * @return 200 with the SVG body, or 404 when the file is unknown, deleted, or gated
     */
    @GetMapping(value = "/{uuid}/qr.svg", produces = "image/svg+xml")
    public ResponseEntity<String> pageQrSvg(@PathVariable String uuid,
                                            @RequestParam(defaultValue = "150") int size,
                                            HttpServletRequest request) {
        Optional<Upload> fileEntity = fileQueryService.getFile(uuid);
        if (fileEntity.isEmpty() || fileEntity.get().deleted || !isPubliclyAccessible(fileEntity.get())) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        try {
            String svg = qrCodeService.renderSvg(FileUtils.getDownloadLink(request, fileEntity.get()),
                    size, "#000000", "#ffffff");
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(svg);
        } catch (QrGenerationException e) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).build();
        }
    }

    /** Mirrors the flag FileViewController puts on the model; kept in sync deliberately. */
    private boolean isPubliclyAccessible(Upload fileEntity) {
        return (fileEntity.passwordHash == null || fileEntity.passwordHash.isBlank())
                && !applicationSettingsService.isAppPasswordEnabled();
    }

    @GetMapping("/download/{token}")
    public ResponseEntity<StreamingResponseBody> downloadFile(@PathVariable String token, HttpServletRequest request) {
        try {
            Optional<UploadShareLink> shareTokenEntity = fileQueryService.getShareTokenEntityByToken(token);
            if (shareTokenEntity.isEmpty() || !validateShareToken(shareTokenEntity.get())) {
                return redirectToSharePage(token);
            }

            UploadShareLink tokenEntity = shareTokenEntity.get();
            if (!tokenEntity.sidecarReady) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
            }
            ResponseEntity.BodyBuilder response = ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename(tokenEntity.upload.name, StandardCharsets.UTF_8).build().toString())
                    .header(HttpHeaders.CONTENT_TYPE, "application/octet-stream");

            if (HttpMethod.HEAD.matches(request.getMethod())) {
                return fileDownloadService.isShareDownloadAvailable(tokenEntity, request)
                        ? response.build()
                        : redirectToSharePage(token);
            }

            StreamingResponseBody responseBody = fileDownloadService.streamFileByShareToken(tokenEntity, request);
            return responseBody == null ? redirectToSharePage(token) : response.body(responseBody);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    private ResponseEntity<StreamingResponseBody> redirectToSharePage(String token) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create("/share/" + token))
                .build();
    }
}
