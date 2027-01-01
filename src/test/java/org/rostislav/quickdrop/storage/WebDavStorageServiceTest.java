package org.rostislav.quickdrop.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.support.StrictFakeWebDavServer;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WebDavStorageServiceTest extends RemoteStorageServiceContractTest {

    private StrictFakeWebDavServer server;
    private WebDavStorageService service;

    @BeforeEach
    void setUp() throws IOException {
        server = new StrictFakeWebDavServer();
        service = serviceWithPrefix("");
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Override
    protected StorageService storageService() {
        return service;
    }

    @Override
    protected void stopServer() {
        server.close();
    }

    @Test
    void closingTwiceUploadsOnce() throws IOException {
        OutputStream out = service.getOutputStream("once");
        out.close();
        out.close();

        assertEquals(1, server.putCount());
    }

    @Test
    void missingKeyPrefixCollectionsAreCreated() throws IOException {
        try (OutputStream out = serviceWithPrefix("apps/quickdrop").getOutputStream("key")) {
            out.write(1);
        }

        assertEquals(Set.of("apps/quickdrop/key"), server.keys());
    }

    private WebDavStorageService serviceWithPrefix(String prefix) {
        return new WebDavStorageService(() -> new WebDavStorageService.WebDavConfig(server.url(), "user", "secret", prefix));
    }
}
