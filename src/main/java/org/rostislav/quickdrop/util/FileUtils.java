package org.rostislav.quickdrop.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.rostislav.quickdrop.entity.ShortLink;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.ArchiveSummary;
import org.rostislav.quickdrop.model.RequesterInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;

/**
 * Static utility methods for file handling, preview type detection, share token
 * validation, streaming, and formatting.
 */
public class FileUtils {
    /** BCrypt refuses to hash anything longer. */
    public static final int MAX_PASSWORD_BYTES = 72;

    private static final Logger logger = LoggerFactory.getLogger(FileUtils.class);
    private static final ObjectMapper MANIFEST_MAPPER = new ObjectMapper();

    /**
     * Extensions treated as plain-text and eligible for the in-browser text preview.
     */
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".txt", ".log", ".md", ".json", ".jsonl", ".yaml", ".yml", ".csv", ".tsv", ".xml",
            ".c", ".cpp", ".cxx", ".h", ".hpp",
            ".java", ".js", ".jsx", ".ts", ".tsx",
            ".py", ".rb", ".go", ".rs", ".cs",
            ".php", ".sh", ".bash", ".zsh", ".css",
            ".html", ".htm", ".sql"
    );

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".svg"
    );

    private static final Set<String> PDF_EXTENSIONS = Set.of(".pdf");
    private static final Set<String> JSON_EXTENSIONS = Set.of(".json", ".jsonl");
    private static final Set<String> CSV_TSV_EXTENSIONS = Set.of(".csv", ".tsv");

    private FileUtils() {
    }

    public static int clampPage(int page) {
        return Math.max(page, 0);
    }

    public static int clampSize(int size) {
        return Math.min(Math.max(size, 1), 100);
    }

    /**
     * Wraps an {@link InputStream} in a {@link StreamingResponseBody} that copies
     * all bytes to the response output stream in 8 KB chunks.
     *
     * <p>The source {@code inputStream} is always closed when streaming finishes
     * (whether it completes normally or throws), so the caller must not close it
     * afterwards.  This is especially important on Windows, where an unclosed
     * {@code FileInputStream} holds an OS-level file lock that prevents other
     * operations (e.g. overwriting the same file) from succeeding.
     *
     * <p>A mid-stream failure (an encrypted source decrypting lazily -- wrong password,
     * corrupted ciphertext -- or a genuine storage I/O error) is caught and logged
     * server-side rather than left to propagate: by the time {@code inputStream.read()} can
     * fail, the response may already be committed with a 200 status, so there is no status
     * code left to change, and letting the exception escape risks its message reaching the
     * client via a container error page.
     *
     * @param inputStream source stream; ownership is transferred to the returned body
     * @return a streaming response body
     */
    public static StreamingResponseBody getStreamingResponseBody(InputStream inputStream) {
        return outputStream -> {
            try (inputStream) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
                outputStream.flush();
            } catch (Exception e) {
                logger.warn("Error streaming response body: {}", e.getMessage());
            }
        };
    }

    /**
     * Resolves the real client IP address from the request.
     *
     * <p>When {@code trustProxyHeaders} is {@code true}, prefers the last {@code X-Forwarded-For}
     * entry, which is the one the nearest proxy wrote, over {@code X-Real-IP}. Earlier entries
     * come from the client. A value that is not an IP address is ignored in favour of
     * {@link jakarta.servlet.http.HttpServletRequest#getRemoteAddr()}. When {@code false},
     * always uses {@code getRemoteAddr()} — a direct client can set either header to
     * whatever it likes, so honoring them unconditionally lets it spoof its logged IP and,
     * worse, defeat any IP-keyed rate limiting by rotating the header per request. Callers
     * should pass {@link org.rostislav.quickdrop.service.ApplicationSettingsService#isTrustedProxyEnabled()},
     * which an admin only enables after confirming a real reverse proxy sits in front of
     * this instance and sets or appends {@code X-Forwarded-For}.
     *
     * @param request           the current HTTP request
     * @param trustProxyHeaders whether to honor {@code X-Forwarded-For}/{@code X-Real-IP}
     * @return a record containing the resolved IP and User-Agent string
     */
    public static RequesterInfo getRequesterInfo(HttpServletRequest request, boolean trustProxyHeaders) {
        String ipAddress = null;

        if (trustProxyHeaders) {
            ipAddress = forwardedClientAddress(request);
        }
        if (ipAddress == null) {
            ipAddress = request.getRemoteAddr();
        }

        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);
        return new RequesterInfo(ipAddress, userAgent);
    }

    private static String forwardedClientAddress(HttpServletRequest request) {
        // A proxy may append its entry as an additional header line rather than extend the first.
        String forwardedFor = null;
        for (Enumeration<String> lines = request.getHeaders("X-Forwarded-For"); lines.hasMoreElements(); ) {
            forwardedFor = lines.nextElement();
        }
        if (forwardedFor == null || forwardedFor.isEmpty()) {
            return ClientAddresses.parse(request.getHeader("X-Real-IP"));
        }
        return ClientAddresses.parse(forwardedFor.substring(forwardedFor.lastIndexOf(',') + 1));
    }

    /** Formats bytes with two decimals, e.g. {@code "1.50 MB"}. */
    public static String formatFileSize(long size) {
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int unitIndex = 0;
        double sizeInUnits = size;

        while (sizeInUnits >= 1024 && unitIndex < units.length - 1) {
            sizeInUnits /= 1024.0;
            unitIndex++;
        }

        return String.format(Locale.ROOT, "%.2f %s", sizeInUnits, units[unitIndex]);
    }

    /** @return absolute download URL, e.g. {@code https://example.com/file/abc-123} */
    public static String getDownloadLink(HttpServletRequest request, Upload fileEntity) {
        return getBaseUrl(request) + "/file/" + fileEntity.uuid;
    }

    /**
     * Prefers {@code X-Forwarded-Proto}/{@code X-Forwarded-Host} so links are correct
     * behind a reverse proxy.
     *
     * @return e.g. {@code https://example.com}, with no trailing slash
     */
    public static String getBaseUrl(HttpServletRequest request) {
        String rawScheme = request.getHeader("X-Forwarded-Proto");
        String scheme = rawScheme != null ? rawScheme : request.getScheme();
        String host = request.getHeader("X-Forwarded-Host");
        if (host == null) {
            host = request.getServerName();
            host += resolvePortSuffix(request, scheme, rawScheme != null);
        }
        return scheme + "://" + host;
    }

    /**
     * If the scheme was forwarded but neither Host nor Port were, request.getServerPort() is
     * the backend's own raw listening port (e.g. 8080) -- pairing that with a forwarded
     * "https" would leak it as "https://host:8080". X-Forwarded-Port is honored if sent;
     * otherwise the scheme's standard port is assumed.
     */
    private static String resolvePortSuffix(HttpServletRequest request, String scheme, boolean schemeForwarded) {
        int port;
        String forwardedPort = request.getHeader("X-Forwarded-Port");
        if (forwardedPort != null) {
            try {
                port = Integer.parseInt(forwardedPort.trim());
            } catch (NumberFormatException e) {
                port = request.getServerPort();
            }
        } else if (schemeForwarded) {
            port = "https".equals(scheme) ? 443 : 80;
        } else {
            port = request.getServerPort();
        }
        boolean defaultPort = ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        return defaultPort ? "" : ":" + port;
    }

    public static String getSharePath(String token) {
        if (token == null) {
            return "";
        }
        return "/share/" + token;
    }

    /** Binary (1024-based) mebibytes, not decimal megabytes. */
    public static long bytesToMegabytes(long bytes) {
        return bytes / 1024 / 1024;
    }

    /** Binary (1024-based) mebibytes, not decimal megabytes. */
    public static long megabytesToBytes(long megabytes) {
        return megabytes * 1024 * 1024;
    }

    private static String lowerName(Upload fileEntity) {
        return fileEntity == null || fileEntity.name == null ? "" : fileEntity.name.toLowerCase(Locale.ROOT);
    }

    /** Priority order is image > pdf > json > csv > text; {@code ""} if none match. */
    public static String determinePreviewType(boolean isImage, boolean isPdf, boolean isJson, boolean isCsv, boolean isText) {
        if (isImage) return "image";
        if (isPdf) return "pdf";
        if (isJson) return "json";
        if (isCsv) return "csv";
        if (isText) return "text";
        return "";
    }

    public static boolean isPreviewableText(Upload fileEntity) {
        String lower = lowerName(fileEntity);
        return TEXT_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    public static boolean isPreviewableImage(Upload fileEntity) {
        String lower = lowerName(fileEntity);
        return IMAGE_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    public static boolean isPreviewablePdf(Upload fileEntity) {
        String lower = lowerName(fileEntity);
        return PDF_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    public static boolean isPreviewableJson(Upload fileEntity) {
        String lower = lowerName(fileEntity);
        return JSON_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    public static boolean isPreviewableCsvOrTsv(Upload fileEntity) {
        String lower = lowerName(fileEntity);
        return CSV_TSV_EXTENSIONS.stream().anyMatch(lower::endsWith);
    }

    /** SVG is served as uploaded: rasterizing it here lets nested {@code <use>} elements exhaust the heap. */
    public static String guessContentType(String fileName, boolean isImage, boolean isText, boolean isPdf) {
        if (isImage) {
            if (fileName.toLowerCase().endsWith(".webp")) return "image/webp";
            if (fileName.toLowerCase().endsWith(".gif")) return "image/gif";
            if (fileName.toLowerCase().endsWith(".png")) return "image/png";
            if (fileName.toLowerCase().endsWith(".svg")) return "image/svg+xml";
            return "image/jpeg";
        }
        if (isPdf) {
            return "application/pdf";
        }
        if (isText) {
            return "text/plain; charset=UTF-8";
        }
        return "application/octet-stream";
    }

    /** A token expiring today is already considered expired. */
    public static boolean validateShareToken(ShortLink token) {
        if (token == null) {
            return false;
        }

        boolean notExpired = token.expirationDate == null || LocalDate.now().isBefore(token.expirationDate);
        boolean hasDownloads = token.remainingUses == null || token.remainingUses > 0;
        return notExpired && hasDownloads;
    }

    public static void streamFile(Path filePathToStream, String uuid, OutputStream outputStream) throws IOException {
        try (InputStream in = Files.newInputStream(filePathToStream)) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = in.read(buffer)) != -1) {
                outputStream.write(buffer, 0, bytesRead);
            }
            outputStream.flush();
        } catch (IOException e) {
            logger.error("Error streaming file for UUID: {}", uuid, e);
            throw e;
        }
    }

    /**
     * Unreadable manifests summarize as empty rather than throwing -- a list page must not
     * fail to render because one row carries a malformed manifest.
     *
     * <p>Must match {@code deriveRootFolder} in {@code upload/zip-builder.js}, which is what
     * the browser used to name the archive, or a folder gets labelled a bundle on the page
     * showing its own folder name.
     */
    public static ArchiveSummary summarizeArchive(String manifest) {
        if (manifest == null || manifest.isBlank()) {
            return ArchiveSummary.EMPTY;
        }
        try {
            JsonNode root = MANIFEST_MAPPER.readTree(manifest);
            if (!root.isArray()) {
                return ArchiveSummary.EMPTY;
            }

            int fileCount = 0;
            String sharedRoot = null;
            boolean bundle = false;

            for (JsonNode entry : root) {
                // Matches the tree renderer, which also treats a typeless entry as a file.
                if ("dir".equals(entry.path("type").asText(null))) {
                    continue;
                }
                fileCount++;

                String path = entry.path("path").asText("").replace('\\', '/');
                String[] parts = path.split("/");
                if (parts.length < 2 || parts[0].isEmpty()) {
                    bundle = true;
                } else if (sharedRoot == null) {
                    sharedRoot = parts[0];
                } else if (!sharedRoot.equals(parts[0])) {
                    bundle = true;
                }
            }

            return new ArchiveSummary(fileCount, bundle || sharedRoot == null);
        } catch (Exception e) {
            logger.warn("Unreadable archive manifest: {}", e.getMessage());
            return ArchiveSummary.EMPTY;
        }
    }

    public static boolean isPasswordTooLong(String password) {
        return password != null && password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES;
    }
}
