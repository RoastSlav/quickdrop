package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rostislav.quickdrop.QuickdropApplication;
import org.rostislav.quickdrop.entity.ApplicationSettingsEntity;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.repository.ApplicationSettingsRepository;
import org.rostislav.quickdrop.repository.FileRepository;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Starts the application twice on one database to check what happens to share links whose
 * sidecar was still being encrypted when the process stopped.
 */
class UnfinishedShareLinkRestartTest {

    @TempDir
    Path dir;

    @Test
    void restartRemovesUnfinishedLinksAndTheirSidecarsBeforeServingRequests() throws Exception {
        Path storage = Files.createDirectory(dir.resolve("files"));
        String uuid = UUID.randomUUID().toString();
        Path unfinishedSidecar = storage.resolve(uuid + "-share-unfinished");
        Path readySidecar = storage.resolve(uuid + "-share-finished");

        try (ConfigurableApplicationContext first = start(event -> {
        })) {
            ApplicationSettingsRepository settingsRepository = first.getBean(ApplicationSettingsRepository.class);
            ApplicationSettingsEntity settings = settingsRepository.findById(1L).orElseThrow();
            settings.setFileStoragePath(storage.toString());
            settingsRepository.save(settings);

            StoredFile file = new StoredFile();
            file.uuid = uuid;
            file.name = "restart.bin";
            file.size = 1;
            file.encrypted = true;
            first.getBean(FileRepository.class).save(file);

            ShortLinkRepository links = first.getBean(ShortLinkRepository.class);
            UploadShareLink unfinished = new UploadShareLink("unfinished", file, null, null);
            unfinished.shareKeyHash = "hash";
            unfinished.sidecarReady = false;
            links.save(unfinished);
            UploadShareLink finished = new UploadShareLink("finished", file, null, null);
            finished.shareKeyHash = "hash";
            links.save(finished);
            Files.writeString(unfinishedSidecar, "partial");
            Files.writeString(readySidecar, "complete");
        }

        AtomicReference<Boolean> presentWhenServerStarted = new AtomicReference<>();
        try (ConfigurableApplicationContext second = start(event -> presentWhenServerStarted.set(
                event.getApplicationContext().getBean(ShortLinkRepository.class).existsByShareToken("unfinished")))) {
            ShortLinkRepository links = second.getBean(ShortLinkRepository.class);
            assertEquals(Boolean.FALSE, presentWhenServerStarted.get());
            assertFalse(Files.exists(unfinishedSidecar));
            assertTrue(links.existsByShareToken("finished"));
            assertTrue(Files.exists(readySidecar));
        }
    }

    private ConfigurableApplicationContext start(ApplicationListener<WebServerInitializedEvent> onServerStart)
            throws IOException {
        Files.createDirectories(Path.of("target", "test-data"));
        return new SpringApplicationBuilder(QuickdropApplication.class)
                .profiles("test")
                .listeners(onServerStart)
                .run("--spring.datasource.url=jdbc:sqlite:" + dir.resolve("restart.db")
                        + "?journal_mode=WAL&busy_timeout=5000&transaction_mode=IMMEDIATE");
    }
}
