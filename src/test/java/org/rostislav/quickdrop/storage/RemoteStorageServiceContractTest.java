package org.rostislav.quickdrop.storage;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.service.EncryptionService;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** Adds the behaviour of backends that upload when the output stream is closed. */
abstract class RemoteStorageServiceContractTest extends StorageServiceContractTest {

    protected abstract void stopServer() throws IOException;

    @Test
    void closingTheOutputStreamAgainDoesNothing() throws IOException {
        OutputStream out = storageService().getOutputStream("closed-twice");
        out.write(1);
        out.close();

        assertDoesNotThrow(out::close);
        assertTrue(storageService().exists("closed-twice"));
    }

    @Test
    void encryptedContentRoundTripsThroughNestedTryResources() throws Exception {
        EncryptionService encryption = new EncryptionService();
        try (OutputStream out = storageService().getOutputStream("sidecar");
             OutputStream encrypted = encryption.getEncryptedOutputStream(out, "key")) {
            encrypted.write("secret".getBytes(StandardCharsets.UTF_8));
        }

        try (InputStream in = encryption.getDecryptedInputStream(storageService().getInputStream("sidecar"), "key")) {
            assertEquals("secret", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void failedUploadThrowsFromClose() throws IOException {
        OutputStream out = storageService().getOutputStream("never-uploaded");
        out.write(1);
        stopServer();

        assertThrows(IOException.class, out::close);
        assertDoesNotThrow(out::close);
    }

    @Test
    void arraysAreWrittenWholeRatherThanByteByByte() throws IOException {
        byte[] block = new byte[1024 * 1024];
        try (OutputStream out = storageService().getOutputStream("large")) {
            assertTimeout(Duration.ofSeconds(3), () -> {
                for (int i = 0; i < 16; i++) {
                    out.write(block);
                }
            });
        }
    }

    @Test
    void keyWithSlashesRoundTrips() throws IOException {
        try (OutputStream out = storageService().getOutputStream("outer/inner/nested")) {
            out.write(7);
        }
        try (OutputStream out = storageService().getOutputStream("outer/inner/sibling")) {
            out.write(8);
        }

        try (InputStream in = storageService().getInputStream("outer/inner/nested")) {
            assertArrayEquals(new byte[]{7}, in.readAllBytes());
        }
    }
}
