package org.rostislav.quickdrop.storage;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link StorageService#exists} answers {@code false} only when the backend says the object is
 * not there; any other failure is thrown. Remote backends are pointed at a stub HTTP server or
 * at a closed port.
 */
class StorageExistsFailureTest {

    private static final String CLOSED_PORT_URL = "http://127.0.0.1:1";

    private HttpServer server;
    private volatile ToIntFunction<String> statusForPath = path -> 404;

    @BeforeEach
    void startStubServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(statusForPath.applyAsInt(exchange.getRequestURI().getPath()), -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopStubServer() {
        server.stop(0);
    }

    private String stubUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static S3StorageService s3(String endpoint) {
        return new S3StorageService(() -> new S3StorageService.S3Config(
                endpoint, "bucket", "us-east-1", "access", "secret", true, ""));
    }

    private static WebDavStorageService webDav(String url) {
        return new WebDavStorageService(() -> new WebDavStorageService.WebDavConfig(url + "/dav", "user", "pass", ""));
    }

    private static AzureBlobStorageService azure(String connectionString) {
        return new AzureBlobStorageService(() -> new AzureBlobStorageService.AzureConfig(
                connectionString, "container", ""));
    }

    private static String azureConnectionString(String endpoint) {
        return "DefaultEndpointsProtocol=http;AccountName=account;AccountKey=a2V5;BlobEndpoint="
                + endpoint + "/account;";
    }

    @Test
    void s3MissingObjectInExistingBucketIsFalse() {
        statusForPath = path -> path.endsWith("/key") ? 404 : 200;
        assertFalse(s3(stubUrl()).exists("key"));
    }

    @Test
    void s3MissingBucketThrows() {
        assertThrows(UncheckedIOException.class, () -> s3(stubUrl()).exists("key"));
    }

    @Test
    void s3RejectedRequestThrows() {
        statusForPath = path -> 403;
        assertThrows(UncheckedIOException.class, () -> s3(stubUrl()).exists("key"));
    }

    @Test
    void s3UnreachableEndpointThrowsFromExistsAndFailsDelete() {
        S3StorageService s3 = s3(CLOSED_PORT_URL);
        assertThrows(UncheckedIOException.class, () -> s3.exists("key"));
        assertFalse(s3.delete("key"));
        assertThrows(IOException.class, () -> s3.getInputStream("key"));
    }

    @Test
    void webDavMissingObjectInExistingCollectionIsFalse() {
        statusForPath = path -> path.endsWith("/key") ? 404 : 200;
        assertFalse(webDav(stubUrl()).exists("key"));
    }

    @Test
    void webDavMissingCollectionThrows() {
        assertThrows(UncheckedIOException.class, () -> webDav(stubUrl()).exists("key"));
    }

    @Test
    void webDavRejectedRequestThrows() {
        statusForPath = path -> 401;
        assertThrows(UncheckedIOException.class, () -> webDav(stubUrl()).exists("key"));
    }

    @Test
    void webDavUnreachableServerThrows() {
        assertThrows(UncheckedIOException.class, () -> webDav(CLOSED_PORT_URL).exists("key"));
    }

    @Test
    void azureMissingBlobInExistingContainerIsFalse() {
        statusForPath = path -> path.endsWith("/key") ? 404 : 200;
        assertFalse(azure(azureConnectionString(stubUrl())).exists("key"));
    }

    @Test
    void azureMissingContainerThrows() {
        assertThrows(UncheckedIOException.class, () -> azure(azureConnectionString(stubUrl())).exists("key"));
    }

    @Test
    void azureRejectedRequestThrows() {
        statusForPath = path -> 403;
        assertThrows(UncheckedIOException.class, () -> azure(azureConnectionString(stubUrl())).exists("key"));
    }

    @Test
    void azureBlankConnectionStringThrows() {
        assertThrows(UncheckedIOException.class, () -> azure("").exists("key"));
    }

    @Test
    void sftpUnreachableServerThrows() {
        SftpStorageService sftp = new SftpStorageService(() -> new SftpStorageService.SftpConfig(
                "127.0.0.1", 1, "user", "pass", "", "/files", ""));
        assertThrows(UncheckedIOException.class, () -> sftp.exists("key"));
    }

    @Test
    void localMissingRootDirectoryThrowsFromExistsAndFailsDelete(@TempDir Path dir) {
        LocalStorageService local = new LocalStorageService(() -> dir.resolve("unmounted").toString());
        assertThrows(UncheckedIOException.class, () -> local.exists("key"));
        assertFalse(local.delete("key"));
    }
}
