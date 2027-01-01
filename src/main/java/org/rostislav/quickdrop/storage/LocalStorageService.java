package org.rostislav.quickdrop.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * {@link StorageService} implementation backed by the local filesystem.
 *
 * <p>The root directory is supplied as a {@code Supplier<String>} and re-read from it on
 * each call, so that admin changes to the storage path take effect immediately.
 */
public class LocalStorageService implements StorageService {
    private static final Logger logger = LoggerFactory.getLogger(LocalStorageService.class);

    private final java.util.function.Supplier<String> rootSupplier;

    public LocalStorageService(java.util.function.Supplier<String> rootSupplier) {
        this.rootSupplier = rootSupplier;
    }

    private Path resolve(String key) {
        return Path.of(rootSupplier.get(), key);
    }

    @Override
    public InputStream getInputStream(String key) throws IOException {
        return new FileInputStream(resolve(key).toFile());
    }

    @Override
    public OutputStream getOutputStream(String key) throws IOException {
        Path path = resolve(key);
        Files.createDirectories(path.getParent());
        return new FileOutputStream(path.toFile(), false);
    }

    @Override
    public void replace(String key, byte[] content) throws IOException {
        Path target = resolve(key);
        Files.createDirectories(target.getParent());
        Path temp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(temp, content, StandardOpenOption.CREATE_NEW);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override
    public boolean exists(String key) {
        Path path = resolve(key);
        try {
            Files.readAttributes(path, BasicFileAttributes.class);
            return true;
        } catch (NoSuchFileException e) {
            if (rootExists()) return false;
            throw new UncheckedIOException("Storage directory is missing: " + rootSupplier.get(), e);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot check " + path, e);
        }
    }

    private boolean rootExists() {
        return Files.isDirectory(Path.of(rootSupplier.get()));
    }

    @Override
    public boolean delete(String key) {
        Path path = resolve(key);
        // Without the directory (e.g. a detached volume) the file cannot be known to be gone.
        if (!rootExists()) {
            logger.error("Storage directory is missing, not deleting: {}", path);
            return false;
        }
        try {
            boolean existed = Files.deleteIfExists(path);
            if (!existed) {
                logger.warn("File already absent from filesystem: {}", path);
            } else {
                logger.info("File deleted from local storage: {}", path);
            }
            return true;
        } catch (IOException e) {
            logger.error("Failed to delete from local storage: {}", path, e);
            return false;
        }
    }

    @Override
    public List<String> listKeySuffix(String suffix) {
        Path root = Path.of(rootSupplier.get());
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        try (var stream = Files.list(root)) {
            return stream
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(suffix))
                    .toList();
        } catch (IOException e) {
            logger.error("Failed to list storage directory: {}", root, e);
            return Collections.emptyList();
        }
    }

    @Override
    public StorageBackend getBackend() {
        return StorageBackend.LOCAL;
    }
}
