package org.rostislav.quickdrop.storage;

import com.github.sardine.DavResource;
import com.github.sardine.Sardine;
import com.github.sardine.SardineFactory;
import com.github.sardine.impl.SardineException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * {@link StorageService} backed by WebDAV (e.g. Nextcloud, ownCloud, generic WebDAV server).
 * <p>
 * Uses Sardine as the HTTP client. A new Sardine instance is created per config refresh
 * and reused across calls.
 */
public class WebDavStorageService implements StorageService {
    private static final Logger logger = LoggerFactory.getLogger(WebDavStorageService.class);

    private final Supplier<WebDavConfig> configSupplier;
    private volatile Sardine sardine;

    public WebDavStorageService(Supplier<WebDavConfig> configSupplier) {
        this.configSupplier = configSupplier;
    }

    public synchronized void refreshClient() {
        WebDavConfig cfg = configSupplier.get();
        // Warn when plain HTTP is used so credentials are not silently transmitted in cleartext.
        String url = cfg.url();
        if (url != null && url.startsWith("http://")) {
            logger.warn("WebDAV URL uses plain HTTP ({}). Credentials will be transmitted in cleartext. " +
                    "Use HTTPS for production deployments.", url.replaceAll(":[^@]*@", ":***@"));
        }
        sardine = SardineFactory.begin(cfg.username(), cfg.password());
        logger.info("WebDAV client refreshed");
    }

    private Sardine getSardine() {
        if (sardine == null) {
            synchronized (this) {
                if (sardine == null) refreshClient();
            }
        }
        return sardine;
    }

    private String fullUrl(String key) {
        WebDavConfig cfg = configSupplier.get();
        String base = cfg.url();
        if (base == null || base.isBlank()) base = "/";
        if (!base.endsWith("/")) base += "/";
        return base + keyPrefix() + key;
    }

    /** The configured prefix with a trailing slash, or an empty string. */
    private String keyPrefix() {
        String prefix = configSupplier.get().keyPrefix();
        if (prefix == null || prefix.isBlank()) return "";
        return prefix.endsWith("/") ? prefix : prefix + "/";
    }

    @Override
    public InputStream getInputStream(String key) throws IOException {
        try {
            return getSardine().get(fullUrl(key));
        } catch (Exception e) {
            throw new IOException("WebDAV GET failed for " + key, e);
        }
    }

    @Override
    public OutputStream getOutputStream(String key) throws IOException {
        // Buffer to a temp file, then stream it to the server via PUT on close,
        // avoiding loading the entire file into a byte[] (OOM risk for large uploads).
        try {
            return UploadOnCloseOutputStream.create("qd-webdav-", tmp -> uploadFromFile(key, tmp));
        } catch (IOException e) {
            throw new IOException("WebDAV write setup failed for " + key, e);
        }
    }

    private void uploadFromFile(String key, Path tmp) throws IOException {
        try (InputStream in = Files.newInputStream(tmp)) {
            ensureParentCollections(key);
            getSardine().put(fullUrl(key), in, "application/octet-stream");
        } catch (Exception e) {
            throw new IOException("WebDAV PUT failed for " + key, e);
        }
    }

    /** PUT does not create collections, so make those between the base URL and the object. */
    private void ensureParentCollections(String key) throws IOException {
        String url = fullUrl(key);
        int baseLength = fullUrl("").length() - keyPrefix().length();
        for (int slash = url.indexOf('/', baseLength); slash >= 0; slash = url.indexOf('/', slash + 1)) {
            try {
                getSardine().createDirectory(url.substring(0, slash + 1));
            } catch (SardineException e) {
                // Usually 405: already there. A real problem makes the PUT fail.
            }
        }
    }

    @Override
    public void replace(String key, byte[] content) throws IOException {
        // A PUT straight onto the key can leave it truncated, so upload beside it and MOVE over.
        String temp = fullUrl(key + "." + UUID.randomUUID() + ".tmp");
        try {
            getSardine().put(temp, content);
            getSardine().move(temp, fullUrl(key), true);
        } catch (Exception e) {
            try {
                getSardine().delete(temp);
            } catch (Exception cleanup) {
                logger.debug("No temporary WebDAV object to remove for {}", key);
            }
            throw new IOException("WebDAV replace failed for " + key, e);
        }
    }

    @Override
    public boolean exists(String key) {
        try {
            if (getSardine().exists(fullUrl(key))) return true;
            // A wrong URL answers 404 too, so the containing collection has to be there.
            if (getSardine().exists(fullUrl(""))) return false;
        } catch (Exception e) {
            throw new UncheckedIOException(new IOException("WebDAV exists check failed for " + key, e));
        }
        throw new UncheckedIOException(new IOException("WebDAV collection not found while checking " + key));
    }

    @Override
    public boolean delete(String key) {
        try {
            getSardine().delete(fullUrl(key));
            return true;
        } catch (SardineException e) {
            if (e.getStatusCode() == 404) return true;
            logger.error("WebDAV delete failed for {}: {}", key, e.getMessage());
            return false;
        } catch (Exception e) {
            logger.error("WebDAV delete failed for {}: {}", key, e.getMessage());
            return false;
        }
    }

    @Override
    public List<String> listKeySuffix(String suffix) {
        try {
            WebDavConfig cfg = configSupplier.get();
            String base = cfg.url();
            if (!base.endsWith("/")) base += "/";
            String prefix = cfg.keyPrefix();
            String listUrl = (prefix != null && !prefix.isBlank()) ? base + (prefix.endsWith("/") ? prefix : prefix + "/") : base;
            List<String> result = new ArrayList<>();
            for (DavResource r : getSardine().list(listUrl)) {
                if (!r.isDirectory()) {
                    String name = r.getName();
                    if (name.endsWith(suffix)) result.add(name);
                }
            }
            return result;
        } catch (Exception e) {
            logger.error("WebDAV list failed with suffix {}: {}", suffix, e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    public StorageBackend getBackend() {
        return StorageBackend.WEBDAV;
    }

    /** @return null on success, or the error message on failure */
    public String testConnection() {
        try {
            refreshClient();
            WebDavConfig cfg = configSupplier.get();
            String base = cfg.url();
            if (base == null || base.isBlank()) return "WebDAV URL is not configured";
            getSardine().exists(base);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    @Override
    public boolean isReachable() {
        try {
            String url = configSupplier.get().url();
            return url != null && !url.isBlank() && getSardine().exists(url);
        } catch (Exception e) {
            logger.debug("WebDAV health probe failed: {}", e.getMessage());
            return false;
        }
    }

    public record WebDavConfig(String url, String username, String password, String keyPrefix) {
    }
}
