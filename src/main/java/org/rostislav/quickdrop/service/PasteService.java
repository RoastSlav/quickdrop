package org.rostislav.quickdrop.service;

import jakarta.servlet.http.HttpServletRequest;
import org.rostislav.quickdrop.entity.ActivityLog;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.model.PasteEntityView;
import org.rostislav.quickdrop.model.UploadRequest;
import org.rostislav.quickdrop.repository.ActivityLogRepository;
import org.rostislav.quickdrop.repository.PasteRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.rostislav.quickdrop.model.RequesterInfo;
import static org.rostislav.quickdrop.util.FileUtils.getRequesterInfo;

/**
 * Service for all paste lifecycle operations: creation, editing, content retrieval,
 * view logging, and paginated admin/public listings.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Paste creation via the chunked-upload pipeline ({@link #createPaste}).</li>
 *   <li>Overwriting paste content ({@link #updatePaste}).</li>
 *   <li>Reading paste content with optional AES decryption ({@link #getPasteContent}).</li>
 *   <li>Logging paste view events ({@link #logPasteView}).</li>
 *   <li>Paginated paste listings for the admin UI ({@link #getPaginatedPastes},
 *       {@link #getDeletedPaginatedPastes}).</li>
 *   <li>Paste-specific analytics aggregates ({@link #getPasteCount},
 *       {@link #getAveragePasteLength}, {@link #getMarkdownPasteCount}).</li>
 * </ul>
 */
@Service
public class PasteService {
    private static final Logger logger = LoggerFactory.getLogger(PasteService.class);

    // Striped by UUID, so saves of one paste run one at a time.
    private final ReentrantLock[] editLocks =
            Stream.generate(ReentrantLock::new).limit(32).toArray(ReentrantLock[]::new);

    private final PasteRepository pasteRepository;
    private final ActivityLogRepository activityLogRepository;
    private final ApplicationSettingsService applicationSettingsService;
    private final EncryptionService encryptionService;
    private final SessionService sessionService;
    private final AsyncFileMergeService asyncFileMergeService;
    private final NotificationService notificationService;
    private final org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    private final StorageService storageService;
    private final ShortLinkService shortLinkService;

    @Lazy
    public PasteService(PasteRepository pasteRepository,
                        ActivityLogRepository activityLogRepository,
                        ApplicationSettingsService applicationSettingsService,
                        EncryptionService encryptionService,
                        SessionService sessionService,
                        @Lazy AsyncFileMergeService asyncFileMergeService,
                        @Lazy NotificationService notificationService,
                        org.springframework.security.crypto.password.PasswordEncoder passwordEncoder,
                        StorageService storageService,
                        @Lazy ShortLinkService shortLinkService) {
        this.pasteRepository = pasteRepository;
        this.activityLogRepository = activityLogRepository;
        this.applicationSettingsService = applicationSettingsService;
        this.encryptionService = encryptionService;
        this.sessionService = sessionService;
        this.asyncFileMergeService = asyncFileMergeService;
        this.notificationService = notificationService;
        this.passwordEncoder = passwordEncoder;
        this.storageService = storageService;
        this.shortLinkService = shortLinkService;
    }

    /**
     * @return number of live (non-deleted) paste entries
     */
    public long getPasteCount() {
        return pasteRepository.countPastes();
    }

    /**
     * Returns the average size of paste content in bytes.
     *
     * @return average paste size, or {@code 0.0} if there are no pastes
     */
    public double getAveragePasteLength() {
        Double avg = pasteRepository.averagePasteLength();
        return avg != null ? avg : 0.0;
    }

    /**
     * @return number of paste entries whose filename ends with {@code .md}
     */
    public long getMarkdownPasteCount() {
        return pasteRepository.countMarkdownPastes();
    }

    /**
     * Returns a paginated list of pastes with pre-aggregated view counts, optionally
     * filtered by a search query. Results are cached per page/size/query combination.
     */
    @Cacheable(value = "adminPastes", key = "'page:' + #pageable.pageNumber + ':size:' + #pageable.pageSize + ':q:' + (#query == null ? '' : #query.toLowerCase())")
    public Page<PasteEntityView> getPaginatedPastes(Pageable pageable, String query) {
        if (query == null || query.isBlank()) {
            return pasteRepository.findPastesWithViewCounts(pageable);
        }
        return pasteRepository.searchPastesWithViewCounts(query, pageable);
    }

    /**
     * Returns a paginated list of soft-deleted pastes with pre-aggregated view counts,
     * optionally filtered by a search query. Results are cached per page/size/query combination.
     */
    @Cacheable(value = "adminDeletedPastes", key = "'page:' + #pageable.pageNumber + ':size:' + #pageable.pageSize + ':q:' + (#query == null ? '' : #query.toLowerCase())")
    public Page<PasteEntityView> getDeletedPaginatedPastes(Pageable pageable, String query) {
        if (query == null || query.isBlank()) {
            return pasteRepository.findDeletedPastesWithViewCounts(pageable);
        }
        return pasteRepository.searchDeletedPastesWithViewCounts(query, pageable);
    }

    /**
     * Creates a new paste from the provided title, content, and syntax hint.
     *
     * <p>The resulting entity is marked {@code hidden}.
     *
     * @param title    paste title (used as the stored filename after sanitization)
     * @param syntax   syntax hint: {@code "markdown"} or any other value for plain text
     * @param password optional access password (cleared when upload passwords are disabled)
     * @param editOnly when {@code true} the password guards editing only; viewing is public
     *                 (also suppresses AES encryption so content can be served without a key)
     * @return the saved {@link Upload} (a {@link Paste} instance), or {@code null} on failure
     * @throws IOException if storing the paste fails
     */
    @CacheEvict(value = {"publicFiles", "adminFiles", "adminPastes", "adminDeletedPastes", "analytics"}, allEntries = true)
    public Upload createPaste(String title,
                              String content,
                              String syntax,
                              boolean keepIndefinitely,
                              String password,
                              boolean immutable,
                              boolean editOnly,
                              HttpServletRequest request) throws IOException {
        PasteUploadOptions options = resolvePasteUploadOptions(keepIndefinitely, password, request);

        // editOnly is only relevant when a password is actually set; if passwords are disabled
        // or no password was provided, the flag has no effect and we normalise it to false.
        boolean effectiveEditOnly = editOnly && options.password() != null && !options.password().isBlank();

        String fileName = sanitizePasteFileName(title, syntax);
        byte[] contentBytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        validatePasteSize(contentBytes);
        RequesterInfo requesterInfo = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());

        UploadRequest uploadRequest = new UploadRequest(
                null,
                options.keepIndefinitely(),
                options.password(),
                true,
                fileName,
                1,
                (long) contentBytes.length,
                requesterInfo.ipAddress(),
                requesterInfo.userAgent(),
                false,
                null,
                null,
                true,
                effectiveEditOnly,
                immutable
        );
        uploadRequest.uploadId = UUID.randomUUID().toString();

        org.rostislav.quickdrop.model.InMemoryMultipartFile inMemoryFile =
                new org.rostislav.quickdrop.model.InMemoryMultipartFile(
                        "file", fileName, "text/plain", contentBytes);

        Upload saved = asyncFileMergeService.submitChunk(uploadRequest, inMemoryFile, 0);
        if (saved != null) {
            activityLogRepository.save(new ActivityLog(saved, EventType.PASTE_CREATE,
                    requesterInfo.ipAddress(), requesterInfo.userAgent()));
            notificationService.notifyFileAction(saved, EventType.PASTE_CREATE);
        }
        return saved;
    }

    /**
     * Overwrites the content of an existing paste.
     *
     * <p>A failed write keeps the previous content. Share links are removed when the
     * content or password of an encrypted paste changes, since they would serve the old
     * copy or ciphertext.
     *
     * <p>Returns {@code null} if the UUID does not refer to a paste or if the paste is
     * already immutable. Throws {@link IllegalArgumentException} if the paste is encrypted
     * but no valid session exists.
     *
     * @param title            new paste title (used to derive the filename)
     * @param password         new access password; blank/{@code null} leaves the paste's
     *                         current password state untouched -- a password field can never
     *                         be pre-filled with the real value, so treating blank as "remove"
     *                         would silently strip protection any time someone edits content
     *                         without retyping the password (mirrors the same convention
     *                         {@link ApplicationSettingsService#updateApplicationSettings}
     *                         already uses for {@code appPassword}/{@code smtpPassword}). A
     *                         non-blank value sets/changes it. {@code editOnly} is fixed at
     *                         creation and not editable here.
     * @param expectedVersion  {@link Paste#version} as it was when the editor loaded the paste
     * @return the updated {@link Paste}, or {@code null} if the UUID is not a paste or is immutable
     * @throws StalePasteException      if the paste was edited since that version
     * @throws IOException              if writing the new content fails
     * @throws IllegalArgumentException if the paste is currently encrypted but no valid session exists
     */
    @CacheEvict(value = {"publicFiles", "adminFiles", "adminPastes", "adminDeletedPastes", "analytics"}, allEntries = true)
    public Paste updatePaste(String uuid,
                             String title,
                             String content,
                             String syntax,
                             boolean keepIndefinitely,
                             boolean setImmutable,
                             String password,
                             long expectedVersion,
                             HttpServletRequest request) throws IOException {
        ReentrantLock lock = editLocks[Math.floorMod(uuid.hashCode(), editLocks.length)];
        lock.lock();
        try {
            Paste paste = pasteRepository.findByUUID(uuid).orElse(null);
            if (paste == null) {
                return null;
            }
            if (paste.deleted) {
                logger.warn("Attempted to edit soft-deleted paste: {}", uuid);
                return null;
            }
            if (paste.version != expectedVersion) {
                throw new StalePasteException(uuid);
            }
            if (paste.immutable) {
                logger.warn("Attempted to edit immutable paste: {}", uuid);
                return null;
            }

            // Proof of current access: an already-encrypted paste requires a valid session before
            // ANY edit is allowed, including changing its own password.
            String existingPassword = paste.encrypted ? getFilePasswordFromSessionToken(request) : null;
            if (paste.encrypted && (existingPassword == null || existingPassword.isBlank())) {
                throw new IllegalArgumentException("Valid paste session is required to edit encrypted pastes.");
            }

            // Blank password = leave the current password state untouched (see javadoc); only the
            // controller-level isUploadPasswordEnabled() gate needs to run when actually changing it,
            // so pass null through resolvePasteUploadOptions when nothing is being changed.
            boolean changingPassword = password != null && !password.isBlank();
            PasteUploadOptions options = resolvePasteUploadOptions(keepIndefinitely, changingPassword ? password : null, request);
            byte[] contentBytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            validatePasteSize(contentBytes);

            // An encrypted paste stays encrypted when the global setting is later switched off.
            // editOnly pastes are never encrypted: their content is publicly viewable.
            boolean encrypt = changingPassword
                    ? !paste.editOnly && (paste.encrypted || applicationSettingsService.isEncryptionEnabled())
                    : paste.encrypted;
            String encryptionPassword = changingPassword ? options.password() : existingPassword;
            String passwordHash = changingPassword ? passwordEncoder.encode(options.password()) : paste.passwordHash;
            boolean linksOutdated = encrypt
                    && (changingPassword || contentDiffers(paste, existingPassword, contentBytes));

            storageService.replace(uuid, encrypt ? encrypt(contentBytes, encryptionPassword) : contentBytes);

            // Reloaded because the write can be slow and the row may have changed meanwhile.
            paste = pasteRepository.findByUUID(uuid).orElse(null);
            if (paste == null || paste.deleted) {
                storageService.delete(uuid);
                return null;
            }
            if (linksOutdated) {
                shortLinkService.purgeLinksForUpload(paste);
            }

            paste.name = sanitizePasteFileName(title, syntax);
            paste.description = null;
            paste.size = contentBytes.length;
            paste.encrypted = encrypt;
            paste.passwordHash = passwordHash;
            if (canSetKeepIndefinitely(request)) {
                paste.keepIndefinitely = options.keepIndefinitely();
            }
            paste.hidden = true;
            paste.uploadDate = LocalDate.now();
            if (setImmutable) {
                paste.immutable = true; // ratchet: can set but never unset via this path
            }
            paste.version++;

            pasteRepository.save(paste);
            if (changingPassword) {
                sessionService.changeFileSessionPassword(request, paste.uuid, options.password());
            }

            RequesterInfo info = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
            activityLogRepository.save(new ActivityLog(paste, EventType.PASTE_EDIT, info.ipAddress(), info.userAgent()));
            notificationService.notifyFileAction(paste, EventType.PASTE_EDIT);
            return paste;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reads and returns the full text content of a paste.
     *
     * <p>Decrypts the content if the paste is encrypted. Returns {@code null} if the
     * UUID is not found, does not refer to a paste, or if an I/O error occurs.
     *
     * @return paste content as a UTF-8 string, or {@code null} on failure
     */
    public String getPasteContent(String uuid, HttpServletRequest request) {
        Optional<Paste> byUuid = pasteRepository.findByUUID(uuid);
        if (byUuid.isEmpty()) {
            return null;
        }

        Paste paste = byUuid.get();
        String password = getFilePasswordFromSessionToken(request);

        try {
            return new String(readContent(paste, password), StandardCharsets.UTF_8);
        } catch (Exception e) {
            logger.error("Unable to read paste content for {}: {}", uuid, e.getMessage());
            return null;
        }
    }

    private byte[] readContent(Paste paste, String password) throws Exception {
        InputStream raw = storageService.getInputStream(paste.uuid);
        try (InputStream in = paste.encrypted ? encryptionService.getDecryptedInputStream(raw, password) : raw) {
            return in.readAllBytes();
        }
    }

    private boolean contentDiffers(Paste paste, String password, byte[] newContent) {
        try {
            return !Arrays.equals(readContent(paste, password), newContent);
        } catch (Exception e) {
            logger.warn("Unable to compare paste content for {}: {}", paste.uuid, e.getMessage());
            return true;
        }
    }

    /**
     * Logs a {@link EventType#PASTE_VIEW} event for a paste.
     * Does nothing if the UUID is not found.
     */
    @CacheEvict(value = {"adminPastes", "adminDeletedPastes", "analytics"}, allEntries = true)
    public void logPasteView(String uuid, HttpServletRequest request) {
        Paste paste = pasteRepository.findByUUID(uuid).orElse(null);
        if (paste == null) return;
        RequesterInfo info = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        activityLogRepository.save(new ActivityLog(paste, EventType.PASTE_VIEW, info.ipAddress(), info.userAgent()));
        notificationService.notifyFileAction(paste, EventType.PASTE_VIEW);
    }

    /**
     * Extracts the cleartext file password from the file session token stored in the
     * HTTP session, if present.
     *
     * @return the file access password, or {@code null} if no session token is present
     */
    private String getFilePasswordFromSessionToken(HttpServletRequest request) {
        Object sessionToken = request.getSession().getAttribute(SessionService.FILE_SESSION_TOKEN_ATTR);
        if (sessionToken == null) {
            return null;
        }
        org.rostislav.quickdrop.model.FileSession fileSession =
                sessionService.getPasswordForFileSessionToken(sessionToken.toString());
        return fileSession == null ? null : fileSession.getPassword();
    }

    /**
     * Resolves the effective upload options for a paste based on admin session state
     * and global settings.
     */
    private PasteUploadOptions resolvePasteUploadOptions(boolean keepIndefinitely,
                                                         String password,
                                                         HttpServletRequest request) {
        boolean keepIndefinitelyValue = canSetKeepIndefinitely(request) && keepIndefinitely;
        boolean uploadPasswordEnabled = applicationSettingsService.isUploadPasswordEnabled();
        String effectivePassword = uploadPasswordEnabled ? password : null;
        return new PasteUploadOptions(keepIndefinitelyValue, effectivePassword);
    }

    private boolean canSetKeepIndefinitely(HttpServletRequest request) {
        return !applicationSettingsService.isKeepIndefinitelyAdminOnly()
                || sessionService.hasValidAdminSession(request);
    }

    /**
     * Validates paste content against the configured max file size, hard-capped at 10 MB.
     *
     * @throws IllegalArgumentException if the limit is exceeded
     */
    private void validatePasteSize(byte[] contentBytes) {
        long maxPasteSize = applicationSettingsService.getMaxFileSize();
        long effectiveMax = Math.min(maxPasteSize, 10 * 1024 * 1024L);
        if (contentBytes.length > effectiveMax) {
            logger.warn("Paste content exceeds maximum size ({} bytes), rejecting", contentBytes.length);
            throw new IllegalArgumentException("Paste exceeds max file size limit.");
        }
    }

    /**
     * Sanitizes a paste title and appends the appropriate extension based on syntax.
     *
     * @param title  paste title, or {@code null} / blank for a default name
     * @param syntax {@code "markdown"} for {@code .md}, anything else for {@code .txt}
     * @return sanitized filename with extension
     */
    private String sanitizePasteFileName(String title, String syntax) {
        String baseName = title == null || title.isBlank() ? "paste" : title.trim();
        String sanitized = baseName.replaceAll("[^a-zA-Z0-9._ -]", "_");
        String lower = sanitized.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            sanitized = sanitized.substring(0, Math.max(0, sanitized.lastIndexOf('.')));
        }
        if (sanitized.isBlank()) {
            sanitized = "paste";
        }
        String extension = "markdown".equalsIgnoreCase(syntax) ? ".md" : ".txt";
        return sanitized + extension;
    }

    private byte[] encrypt(byte[] content, String password) throws IOException {
        ByteArrayOutputStream encrypted = new ByteArrayOutputStream();
        try (OutputStream out = encryptionService.getEncryptedOutputStream(encrypted, password)) {
            out.write(content);
        } catch (Exception e) {
            throw new IOException("Failed to encrypt paste", e);
        }
        return encrypted.toByteArray();
    }

    /**
     * Resolved options for a paste upload after admin and settings checks have been applied.
     *
     * @param keepIndefinitely effective keep-indefinitely flag
     * @param password         effective access password (may be {@code null} if disabled)
     */
    private record PasteUploadOptions(boolean keepIndefinitely, String password) {
    }
}
