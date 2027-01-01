package org.rostislav.quickdrop.storage;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SftpStorageServiceTest extends RemoteStorageServiceContractTest {

    @TempDir
    Path tempDir;

    private SshServer server;
    private SftpStorageService service;

    @BeforeEach
    void setUp() throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("root"));
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("host-key")));
        server.setPasswordAuthenticator((user, password, session) -> "secret".equals(password));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        server.start();
        int port = server.getPort();
        service = new SftpStorageService(() ->
                new SftpStorageService.SftpConfig("127.0.0.1", port, "user", "secret", "", "/", ""));
    }

    @AfterEach
    void tearDown() throws IOException {
        server.stop(true);
    }

    @Override
    protected StorageService storageService() {
        return service;
    }

    @Override
    protected void stopServer() throws IOException {
        server.stop(true);
    }

    @Test
    void failedReadDisconnectsTheSession() throws InterruptedException {
        assertThrows(IOException.class, () -> service.getInputStream("missing"));

        long deadline = System.currentTimeMillis() + 5000;
        while (!server.getActiveSessions().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(server.getActiveSessions().isEmpty());
    }
}
