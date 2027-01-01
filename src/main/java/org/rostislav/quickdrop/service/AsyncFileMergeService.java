package org.rostislav.quickdrop.service;

import jakarta.annotation.PostConstruct;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.ChunkInfo;
import org.rostislav.quickdrop.model.UploadRequest;
import org.rostislav.quickdrop.repository.UploadRepository;
import org.rostislav.quickdrop.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.rostislav.quickdrop.util.FileUtils.formatFileSize;

/**
 * Merges chunked file uploads into a single file asynchronously.
 *
 * <p>Each upload (keyed by upload id) gets its own {@link MergeTask}, which collects the
 * chunks staged by {@link #submitChunk(UploadRequest, MultipartFile, int)} and is handed to
 * the shared thread pool once all of them have arrived. Callers can either wait for the
 * merge to finish, or return immediately and poll {@link #getUploadStatus(String)}.
 *
 * <p>A background TTL sweeper runs every {@value #TASK_TTL_MINUTES} minutes to evict
 * entries for uploads that were abandoned before the last chunk arrived.
 */
@Service
public class AsyncFileMergeService {
    private static final Logger logger = LoggerFactory.getLogger(AsyncFileMergeService.class);
    private static final int MAX_CONCURRENT_MERGES = 20;
    private static final long TASK_TTL_MINUTES = 60;
    // Caps totalChunks to prevent DoS via Integer.MAX_VALUE
    public static final int MAX_TOTAL_CHUNKS = 10_000;
    private static final String CHUNK_DIR_NAME = ".upload-chunks";

    /**
     * Character set permitted in an upload id, which becomes part of an on-disk filename.
     *
     * <p>Excludes {@code .}, {@code /} and {@code \}, so no accepted value can contain a
     * {@code ..} segment or a path separator. Real clients send {@code crypto.randomUUID()},
     * which this admits; the bound exists so a caller cannot push the composed name past
     * the filesystem's per-name length limit either.
     */
    private static final java.util.regex.Pattern SAFE_UPLOAD_ID =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final ConcurrentMap<String, MergeTask> mergeTasks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Instant> abortedUploads = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, UploadCompletion> completedUploads = new ConcurrentHashMap<>();
    // Only uploads with every chunk staged are submitted, so no worker ever waits on a client.
    // CallerRunsPolicy throttles submitters once the pool and queue are full.
    private final ThreadPoolExecutor executorService = new ThreadPoolExecutor(
            MAX_CONCURRENT_MERGES, MAX_CONCURRENT_MERGES,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(MAX_CONCURRENT_MERGES),
            new ThreadPoolExecutor.CallerRunsPolicy()
    );
    private final ScheduledExecutorService ttlSweeper = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "merge-task-ttl-sweeper");
        t.setDaemon(true);
        return t;
    });
    private final ApplicationSettingsService applicationSettingsService;
    private final EncryptionService encryptionService;
    private final FileQueryService fileQueryService;
    private final FileLifecycleService fileLifecycleService;
    private final UploadRepository uploadRepository;
    private final StorageService storageService;
    /** Last staging directory actually used, so the resolution outcome is logged on change rather than per chunk. */
    private final java.util.concurrent.atomic.AtomicReference<String> lastStagingDir =
            new java.util.concurrent.atomic.AtomicReference<>();

    public AsyncFileMergeService(ApplicationSettingsService applicationSettingsService,
                                 EncryptionService encryptionService,
                                 FileQueryService fileQueryService,
                                 FileLifecycleService fileLifecycleService,
                                 UploadRepository uploadRepository,
                                 StorageService storageService) {
        this.applicationSettingsService = applicationSettingsService;
        this.encryptionService = encryptionService;
        this.fileQueryService = fileQueryService;
        this.fileLifecycleService = fileLifecycleService;
        this.uploadRepository = uploadRepository;
        this.storageService = storageService;
        executorService.allowCoreThreadTimeOut(true);
        ttlSweeper.scheduleAtFixedRate(this::evictStaleTasks, TASK_TTL_MINUTES, TASK_TTL_MINUTES, TimeUnit.MINUTES);
    }

    /**
     * Resolves the current chunk-staging directory, re-reading {@code fileStoragePath} on
     * every call rather than caching it — the setting can change at runtime (admin edits
     * it with no restart required) and tests redirect it per-method via a fresh
     * {@code @TempDir}, neither of which a value computed once in the constructor would
     * ever observe, since this service is a Spring singleton constructed exactly once.
     * Mirrors the {@code Supplier<String>}-based live re-read {@link
     * org.rostislav.quickdrop.storage.LocalStorageService} already uses for the same reason.
     *
     * <p>NOT {@code System.getProperty("java.io.tmpdir")}: in a container that's typically
     * an unmounted, often tmpfs-backed path with no relation to how much real disk space is
     * actually available, so it can fail with ENOSPC on ordinary-sized uploads even when the
     * configured storage volume has plenty of room. {@code fileStoragePath} is only
     * consulted by {@code LocalStorageService} for final placement, but it's still the one
     * local, disk-backed directory every deployment is already expected to mount (see
     * README), so it's a safe place to stage chunks regardless of which backend is actually
     * active.
     *
     * <p>{@code getAbsoluteFile()} is required, not cosmetic: {@code fileStoragePath}
     * defaults to the relative string {@code "files"}, and {@code MultipartFile.transferTo
     * (File)} only does a direct file copy when the destination is absolute — for a relative
     * {@code File} it delegates to the Servlet API's {@code Part.write(String)}, which
     * resolves relative paths against the *container's* temp/work directory (e.g. Tomcat's
     * own {@code work/Tomcat/...} tree), not the app's working directory. A relative
     * directory here silently redirects every chunk write into that ephemeral location
     * instead of the real storage volume — {@code FileNotFoundException} on every upload.
     *
     * <p>Falls back to {@code java.io.tmpdir} (the long-standing behaviour, and always an
     * existing absolute directory) if the preferred location cannot be created or written
     * to — e.g. a read-only or restrictively-mounted volume. Staging must never be able to
     * take uploads down entirely just because the preferred directory is unavailable.
     */
    private File resolveTempDir() {
        File preferred = new File(applicationSettingsService.getFileStoragePath(), CHUNK_DIR_NAME).getAbsoluteFile();
        if (ensureUsableDirectory(preferred)) {
            noteStagingDir(preferred, null);
            return preferred;
        }

        File fallback = new File(System.getProperty("java.io.tmpdir"), CHUNK_DIR_NAME).getAbsoluteFile();
        if (ensureUsableDirectory(fallback)) {
            noteStagingDir(fallback, preferred);
            return fallback;
        }

        // Both unusable: return the OS temp dir itself, which always exists. The write will
        // surface a real error if even that fails, rather than us inventing a worse one.
        File lastResort = new File(System.getProperty("java.io.tmpdir")).getAbsoluteFile();
        noteStagingDir(lastResort, preferred);
        return lastResort;
    }

    /**
     * Creates {@code dir} if needed and confirms it is writable.
     *
     * <p>Uses {@link Files#createDirectories} rather than {@link File#mkdirs()} specifically
     * so a failure carries the real OS-level reason (permission denied, read-only file
     * system, no space left) instead of {@code mkdirs()}'s bare {@code false}, which
     * previously made a broken staging directory look identical to a working one right up
     * until every upload failed with a bare {@code FileNotFoundException}.
     */
    private boolean ensureUsableDirectory(File dir) {
        try {
            Files.createDirectories(dir.toPath());
        } catch (IOException e) {
            logger.error("Cannot create chunk staging directory {}: {}", dir, e.toString());
            return false;
        }
        if (!dir.isDirectory()) {
            logger.error("Chunk staging path {} exists but is not a directory", dir);
            return false;
        }
        if (!dir.canWrite()) {
            logger.error("Chunk staging directory {} is not writable", dir);
            return false;
        }
        return true;
    }

    /** Logs the staging location only when it changes, so this never spams once per chunk. */
    private void noteStagingDir(File chosen, File rejectedPreferred) {
        String previous = lastStagingDir.getAndSet(chosen.getPath());
        if (chosen.getPath().equals(previous)) {
            return;
        }
        if (rejectedPreferred == null) {
            logger.info("Staging upload chunks in {}", chosen);
        } else {
            logger.warn("Chunk staging directory {} is unusable; falling back to {}. " +
                    "Uploads will work, but large uploads are limited by that filesystem's free space.",
                    rejectedPreferred, chosen);
        }
    }

    // Uploads are tracked in memory, so chunks staged by an earlier run can never be merged.
    // Runs before the server accepts requests.
    @PostConstruct
    void deleteLeftoverChunks() {
        int deleted = 0;
        for (String root : new String[]{applicationSettingsService.getFileStoragePath(),
                System.getProperty("java.io.tmpdir")}) {
            File[] leftovers = new File(root, CHUNK_DIR_NAME).listFiles((dir, name) -> name.contains("_chunk_"));
            if (leftovers == null) {
                continue;
            }
            for (File leftover : leftovers) {
                if (deleteChunkFile(leftover) == DeleteResult.DELETED) {
                    deleted++;
                }
            }
        }
        if (deleted > 0) {
            logger.info("Deleted {} chunk(s) left over from an earlier run", deleted);
        }
    }

    /**
     * Saves a chunk to the temp directory and enqueues it for merging.
     *
     * <p>A {@link MergeTask} is created for the upload on the first chunk and reused for
     * subsequent chunks. When the last chunk (index {@code totalChunks - 1}) is submitted
     * the caller blocks until the merge thread finishes writing and saving the file, and
     * the resulting {@link Upload} is returned. For non-final chunks {@code null} is
     * returned immediately.
     *
     * @param request        metadata for the upload (filename, total chunk count, password, etc.)
     * @param multipartChunk the chunk bytes received from the HTTP request
     * @param chunkNumber    zero-based chunk index
     * @return the saved {@link Upload} after the last chunk, or {@code null} for intermediate chunks
     * @throws IOException if saving the chunk to disk or waiting on the merge future fails
     */
    public Upload submitChunk(UploadRequest request, MultipartFile multipartChunk, int chunkNumber) throws IOException {
        return submitChunk(request, multipartChunk, chunkNumber, true);
    }

    public Upload submitChunk(UploadRequest request, MultipartFile multipartChunk, int chunkNumber,
                              boolean waitForCompletion) throws IOException {
        if (request.totalChunks > MAX_TOTAL_CHUNKS) {
            throw new IllegalArgumentException(
                    "totalChunks " + request.totalChunks + " exceeds the maximum allowed value of " + MAX_TOTAL_CHUNKS);
        }

        // Use uploadId as the temp-file prefix — never the user-supplied filename, which
        // could contain path-traversal sequences or OS-reserved characters.
        //
        // The id is validated rather than merely preferred: it is attacker-controlled on
        // the HTTP path (an optional request param) and is concatenated into a filesystem
        // path below, so an unchecked value like "../../../etc/cron.d/pwn" writes
        // attacker-chosen bytes outside the staging directory. There is deliberately no
        // fileName fallback any more — falling back moved the same taint to a different
        // parameter instead of removing it, and every caller already supplies an id.
        String taskKey = requireSafeUploadId(request.uploadId);
        if (isRecentlyAborted(taskKey)) {
            throw new UploadAbortedException("Upload was aborted");
        }
        boolean isLastChunk = (chunkNumber == request.totalChunks - 1);
        UploadCompletion previous = completedUploads.get(taskKey);
        if (previous != null && "failed".equals(previous.status())) {
            if (isLastChunk && waitForCompletion) {
                throw new IOException(previous.error());
            }
            return null;
        }

        // Attempt-unique filename: a resubmission of the same chunk number (network retry)
        // must never share an on-disk path with an earlier submission of that same chunk
        // number. If it did, enqueueChunk()'s dedup cleanup (which deletes the *duplicate's*
        // file) would actually delete the still-pending original's file out from under it,
        // since both ChunkInfo.chunkFile references would point at the same path -- the
        // original then hits FileNotFoundException when the drain loop finally reaches it,
        // aborting the whole upload. evictStaleTasks()'s cleanup glob matches on
        // startsWith(taskKey + "_chunk_"), so the added suffix doesn't break that.
        File stagingDir = resolveTempDir();
        File savedChunk = new File(stagingDir, taskKey + "_chunk_" + chunkNumber + "_" + UUID.randomUUID());
        // Belt and braces over the taskKey validation above: this is the line that actually
        // writes attacker-supplied bytes, so it enforces the containment property itself
        // rather than trusting that every path feeding it stayed safe.
        requireInsideStagingDir(stagingDir, savedChunk);
        multipartChunk.transferTo(savedChunk);
        logger.info("Chunk {} for file {} saved to {}", chunkNumber, request.fileName, savedChunk.getAbsolutePath());
        File stagedManifest = stageManifest(request, stagingDir, taskKey);

        if (isRecentlyAborted(taskKey)) {
            deleteChunkFile(savedChunk);
            if (stagedManifest != null) {
                deleteChunkFile(stagedManifest);
            }
            throw new UploadAbortedException("Upload was aborted");
        }

        MergeTask mergeTask = mergeTasks.computeIfAbsent(taskKey, key -> new MergeTask(request));
        mergeTask.applyArchiveMetadata(request);
        if (!mergeTask.enqueueChunk(new ChunkInfo(chunkNumber, savedChunk, isLastChunk), stagedManifest)) {
            throw new UploadAbortedException("Upload was aborted");
        }

        if (isLastChunk && waitForCompletion) {
            try {
                return mergeTask.getMergeCompletionFuture().get();
            } catch (InterruptedException e) {
                logger.error("Error waiting for merge completion: {}", e.getMessage());
                Thread.currentThread().interrupt();
                throw new IOException("Merge task interrupted", e);
            } catch (ExecutionException e) {
                logger.error("Error waiting for merge completion: {}", e.getMessage());
                throw new IOException("Merge task failed", e);
            }
        }
        return null;
    }

    /**
     * Moves the request's archive manifest to a staging file, so that a pending upload does
     * not hold it in memory. The name keeps the chunk prefix that cleanup matches on.
     *
     * @return the staged file, or {@code null} if the request carries no manifest
     */
    private File stageManifest(UploadRequest request, File stagingDir, String taskKey) throws IOException {
        String manifest = request.archiveManifest;
        request.archiveManifest = null;
        if (manifest == null || manifest.isBlank()) {
            return null;
        }
        File staged = new File(stagingDir, taskKey + "_chunk_manifest_" + UUID.randomUUID());
        requireInsideStagingDir(stagingDir, staged);
        Files.writeString(staged.toPath(), manifest);
        return staged;
    }

    public UploadProgress getUploadStatus(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return new UploadProgress("unknown", null, "Upload id is required", null, null);
        }

        String taskKey = uploadId.trim();
        UploadCompletion completion = completedUploads.get(taskKey);
        if (completion != null) {
            return completion.toProgress();
        }

        MergeTask task = mergeTasks.get(taskKey);
        if (task != null) {
            return new UploadProgress("processing", null, null, task.processedChunks, task.request.totalChunks);
        }

        if (isRecentlyAborted(taskKey)) {
            return new UploadProgress("aborted", null, "Upload was aborted", null, null);
        }

        return new UploadProgress("unknown", null, "Upload not found", null, null);
    }

    /**
     * Marks an upload as abandoned and requests cleanup of its merge task and temp chunks.
     *
     * @param uploadId stable per-upload identifier sent by the browser
     * @return {@code true} if a live task was found or any chunk files were removed
     */
    public boolean abortUpload(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return false;
        }

        String taskKey = uploadId.trim();
        abortedUploads.put(taskKey, Instant.now());
        MergeTask task = mergeTasks.remove(taskKey);
        if (task != null) {
            task.abort("client abort");
        }

        int deletedChunks = cleanUpChunks(taskKey);
        if (task == null) {
            logger.info("Abort requested for inactive upload {}; cleaned {} temporary chunk(s)",
                    taskKey, deletedChunks);
            return deletedChunks > 0;
        }

        logger.info("Abort requested for upload {} ({}); cleaned {} queued temporary chunk(s)",
                taskKey, task.request.fileName, deletedChunks);
        return true;
    }

    /**
     * Removes {@link MergeTask} entries whose last activity timestamp is older than
     * {@value #TASK_TTL_MINUTES} minutes. Called periodically by the TTL sweeper.
     */
    private void evictStaleTasks() {
        Instant threshold = Instant.now().minusSeconds(TASK_TTL_MINUTES * 60);
        Iterator<Map.Entry<String, MergeTask>> it = mergeTasks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, MergeTask> entry = it.next();
            MergeTask task = entry.getValue();
            // A merging upload no longer depends on the client, so it cannot be inactive.
            if (!task.merging && task.lastActivityAt.isBefore(threshold)) {
                it.remove();
                abortedUploads.put(entry.getKey(), Instant.now());
                task.abort("inactivity timeout");
                int deletedChunks = cleanUpChunks(entry.getKey(), task.request.totalChunks);
                logger.warn("Evicted stale upload {} ({}) after {} minutes of inactivity; cleaned {} temporary chunk(s)",
                        entry.getKey(), task.request.fileName, TASK_TTL_MINUTES, deletedChunks);
            }
        }
        abortedUploads.entrySet().removeIf(entry -> entry.getValue().isBefore(threshold));
        completedUploads.entrySet().removeIf(entry -> entry.getValue().completedAt().isBefore(threshold));
    }

    /**
     * Deletes all temporary chunk files created for a given upload request.
     *
     * @param request the upload request whose chunks should be removed
     */
    private int cleanUpChunks(UploadRequest request) {
        return cleanUpChunks(getTaskKey(request), request.totalChunks);
    }

    private int cleanUpChunks(String taskKey) {
        return cleanUpChunks(taskKey, -1);
    }

    private int cleanUpChunks(String taskKey, int totalChunks) {
        // totalChunks is unused: chunk files are named taskKey + "_chunk_" + chunkNumber
        // + "_" + a per-attempt random UUID (see submitChunk()'s comment on why), so an
        // exact-name reconstruction like "taskKey + "_chunk_" + i" can never match a real
        // file on disk and silently deletes nothing -- a prefix glob is the only naming
        // scheme that actually works here, regardless of whether totalChunks is known.
        int deleted = 0;
        int failed = 0;

        File[] chunkFiles = resolveTempDir().listFiles((dir, name) -> name.startsWith(taskKey + "_chunk_"));
        if (chunkFiles != null) {
            for (File chunkFile : chunkFiles) {
                DeleteResult result = deleteChunkFile(chunkFile);
                if (result == DeleteResult.DELETED) {
                    deleted++;
                } else if (result == DeleteResult.FAILED) {
                    failed++;
                }
            }
        }

        if (deleted > 0 || failed > 0) {
            logger.info("Cleaned up {} temporary chunk(s) for upload {} ({} failed)",
                    deleted, taskKey, failed);
        }
        return deleted;
    }

    private boolean isRecentlyAborted(String taskKey) {
        Instant abortedAt = abortedUploads.get(taskKey);
        if (abortedAt == null) {
            return false;
        }
        Instant threshold = Instant.now().minusSeconds(TASK_TTL_MINUTES * 60);
        if (abortedAt.isBefore(threshold)) {
            abortedUploads.remove(taskKey, abortedAt);
            return false;
        }
        return true;
    }

    private DeleteResult deleteChunkFile(File chunkFile) {
        if (!chunkFile.exists()) {
            return DeleteResult.MISSING;
        }
        if (chunkFile.delete()) {
            return DeleteResult.DELETED;
        }
        logger.warn("Failed to delete chunk file: {}", chunkFile.getAbsolutePath());
        return DeleteResult.FAILED;
    }

    /**
     * @return {@code uploadId} unchanged if it is safe to embed in a filename
     * @throws IllegalArgumentException if it is missing or contains anything outside
     *                                  {@link #SAFE_UPLOAD_ID} — notably path separators
     *                                  or {@code ..} segments
     */
    private static String requireSafeUploadId(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            throw new IllegalArgumentException("uploadId is required");
        }
        if (!SAFE_UPLOAD_ID.matcher(uploadId).matches()) {
            throw new IllegalArgumentException(
                    "uploadId must be 1-64 characters of letters, digits, '-' or '_'");
        }
        return uploadId;
    }

    /**
     * Fails unless {@code child} resolves to a location inside {@code stagingDir}.
     *
     * <p>Compares canonical paths so symlinked or {@code ..}-containing paths are resolved
     * before the check — {@code getAbsolutePath()} would preserve a {@code ..} segment and
     * compare as if it were inside.
     */
    private static void requireInsideStagingDir(File stagingDir, File child) throws IOException {
        String dir = stagingDir.getCanonicalPath();
        String target = child.getCanonicalPath();
        if (!target.startsWith(dir.endsWith(File.separator) ? dir : dir + File.separator)) {
            throw new IOException("Refusing to write a chunk outside the staging directory");
        }
    }

    private String getTaskKey(UploadRequest request) {
        return request.uploadId;
    }

    private enum DeleteResult {
        DELETED,
        FAILED,
        MISSING
    }

    public record UploadProgress(String status, String uuid, String error,
                                 Integer processedChunks, Integer totalChunks) {
    }

    private record UploadCompletion(Instant completedAt, String status, String uuid, String error) {
        static UploadCompletion complete(Upload upload) {
            return new UploadCompletion(Instant.now(), "complete", upload.uuid, null);
        }

        static UploadCompletion failed(String error) {
            return new UploadCompletion(Instant.now(), "failed", null, error);
        }

        static UploadCompletion aborted() {
            return new UploadCompletion(Instant.now(), "aborted", null, "Upload was aborted");
        }

        UploadProgress toProgress() {
            return new UploadProgress(status, uuid, error, null, null);
        }
    }

    /**
     * Collects the staged chunks of one upload, then writes them in order to the storage
     * backend, encrypting if configured, and completes {@link #mergeCompletionFuture} with
     * the saved {@link Upload}.
     */
    private class MergeTask implements Runnable {
        private final CompletableFuture<Upload> mergeCompletionFuture = new CompletableFuture<>();
        private final UploadRequest request;
        // Held so abort can cancel a queued or running merge.
        volatile Future<?> future;
        // Keyed by chunk number; also guards stagedBytes and the switch to merging.
        private final TreeMap<Integer, ChunkInfo> chunks = new TreeMap<>();
        // Read once so a settings change mid-upload cannot move the goalposts.
        private final long maxFileSize = applicationSettingsService.getMaxFileSize();
        private long stagedBytes = 0;
        // Guarded by chunks; not replaced once merging.
        private File manifestFile;
        private volatile boolean merging;
        private volatile int processedChunks = 0;
        private String uuid;
        private volatile boolean aborted;
        private volatile Instant lastActivityAt = Instant.now();

        MergeTask(UploadRequest request) {
            this.request = request;
            do {
                uuid = UUID.randomUUID().toString();
            } while (uploadRepository.findByUUID(uuid).isPresent());
        }

        public boolean enqueueChunk(ChunkInfo chunkInfo, File stagedManifest) {
            lastActivityAt = Instant.now();
            boolean tooLarge;
            synchronized (chunks) {
                if (aborted) {
                    deleteChunkFile(chunkInfo.chunkFile);
                    if (stagedManifest != null) {
                        deleteChunkFile(stagedManifest);
                    }
                    return false;
                }
                if (stagedManifest != null) {
                    keepManifest(stagedManifest);
                }
                if (chunkInfo.chunkNumber >= request.totalChunks
                        || chunks.putIfAbsent(chunkInfo.chunkNumber, chunkInfo) != null) {
                    logger.warn("Duplicate or out-of-range chunk {} for file {}, dropping it",
                            chunkInfo.chunkNumber, request.fileName);
                    deleteChunkFile(chunkInfo.chunkFile);
                    return true;
                }
                // The declared fileSize is the client's word; this is what actually arrived,
                // so it is the only size check a caller cannot talk past.
                stagedBytes += chunkInfo.chunkFile.length();
                tooLarge = stagedBytes > maxFileSize;
                if (!tooLarge) {
                    if (chunks.size() < request.totalChunks) {
                        return true;
                    }
                    merging = true;
                }
            }
            if (tooLarge) {
                rejectAsTooLarge();
            } else {
                // Outside the lock: with CallerRunsPolicy this may run the merge right here.
                future = executorService.submit(this);
            }
            return true;
        }

        private void keepManifest(File stagedManifest) {
            if (merging) {
                deleteChunkFile(stagedManifest);
                return;
            }
            if (manifestFile != null) {
                deleteChunkFile(manifestFile);
            }
            manifestFile = stagedManifest;
        }

        private void rejectAsTooLarge() {
            IOException error = new IOException("Upload exceeds the maximum file size of "
                    + formatFileSize(maxFileSize) + ".");
            logger.warn("Rejecting upload {}: {}", request.fileName, error.getMessage());
            completedUploads.put(getTaskKey(request), UploadCompletion.failed(error.getMessage()));
            mergeCompletionFuture.completeExceptionally(error);
            mergeTasks.remove(getTaskKey(request), this);
            cleanUpChunks(request);
        }

        public void applyArchiveMetadata(UploadRequest latestRequest) {
            if (!latestRequest.archiveUpload) {
                return;
            }
            synchronized (request) {
                request.archiveUpload = true;
                if (latestRequest.archiveName != null && !latestRequest.archiveName.isBlank()) {
                    request.archiveName = latestRequest.archiveName;
                }
            }
        }

        public CompletableFuture<Upload> getMergeCompletionFuture() {
            return mergeCompletionFuture;
        }

        public void abort(String reason) {
            aborted = true;
            mergeCompletionFuture.completeExceptionally(new CancellationException("Upload aborted: " + reason));
            Future<?> f = future;
            if (f != null) {
                f.cancel(true);
            }
        }

        @Override
        public void run() {
            boolean shouldEncrypt = fileQueryService.shouldEncrypt(request);
            try {
                OutputStream baseOut = storageService.getOutputStream(uuid);
                OutputStream finalOut = shouldEncrypt
                        ? encryptionService.getEncryptedOutputStream(baseOut, request.password)
                        : new BufferedOutputStream(baseOut);

                try (finalOut) {
                    for (ChunkInfo chunk : chunks.values()) {
                        if (aborted) {
                            throw new IOException("Upload was aborted while merging");
                        }
                        try (InputStream in = new BufferedInputStream(new FileInputStream(chunk.chunkFile))) {
                            in.transferTo(finalOut);
                        }
                        if (!chunk.chunkFile.delete()) {
                            logger.warn("Failed to delete chunk file: {}", chunk.chunkFile.getAbsolutePath());
                        }
                        processedChunks++;
                        logger.info("Merged chunk {} for file {}", chunk.chunkNumber, request.fileName);
                    }
                }
                logger.info("All {} chunks merged for file {}", request.totalChunks, request.fileName);

                if (aborted) {
                    throw new IOException("Upload was aborted before saving");
                }

                request.fileSize = stagedBytes;
                if (manifestFile != null) {
                    request.archiveManifest = Files.readString(manifestFile.toPath());
                    deleteChunkFile(manifestFile);
                }

                Upload upload = fileLifecycleService.saveFile(request, uuid);
                if (upload == null) {
                    throw new IOException("Saving file " + request.fileName + " failed");
                }

                logger.info("File {} saved successfully with UUID {}", request.fileName, upload.uuid);
                completedUploads.put(getTaskKey(request), UploadCompletion.complete(upload));
                mergeCompletionFuture.complete(upload);
            } catch (Exception e) {
                if (aborted) {
                    logger.info("Upload {} ({}) was aborted before completion", getTaskKey(request), request.fileName);
                    completedUploads.put(getTaskKey(request), UploadCompletion.aborted());
                } else {
                    logger.error("Error merging chunks for file {}: {}", request.fileName, e.getMessage());
                    completedUploads.put(getTaskKey(request), UploadCompletion.failed(e.getMessage()));
                }
                mergeCompletionFuture.completeExceptionally(e);
                cleanUpPartialStorageObject();
                int deletedChunks = cleanUpChunks(request);
                logger.info("Upload cleanup for {} ({}) removed {} temporary chunk(s)",
                        getTaskKey(request), request.fileName, deletedChunks);
            } finally {
                mergeTasks.remove(getTaskKey(request));
            }
        }

        private void cleanUpPartialStorageObject() {
            if (uuid == null) {
                return;
            }
            boolean existed = true;
            try {
                existed = storageService.exists(uuid);
            } catch (UncheckedIOException e) {
                logger.warn("Cannot check for a partial storage object of upload {}", request.fileName, e);
            }
            if (storageService.delete(uuid)) {
                if (!existed) {
                    logger.info("No committed partial storage object found for upload {}", request.fileName);
                    return;
                }
                logger.info("Removed partial storage object {} for upload {}", uuid, request.fileName);
            } else {
                logger.warn("Failed to remove partial storage object {} for upload {}", uuid, request.fileName);
            }
        }
    }
}
