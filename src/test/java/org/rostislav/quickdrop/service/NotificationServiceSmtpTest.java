package org.rostislav.quickdrop.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.MessageSource;

import java.io.*;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * SMTP transport security of {@link NotificationService}, checked against a throwaway
 * server on the loopback interface that offers no STARTTLS. No mail leaves the machine.
 */
@ExtendWith(MockitoExtension.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class NotificationServiceSmtpTest {

    @Mock
    private ApplicationSettingsService settings;
    @Mock
    private MessageSource messageSource;

    @Test
    void startTlsEnabledNeverSendsCredentialsToAServerWithoutStartTls() throws Exception {
        try (LoopbackSmtpServer server = new LoopbackSmtpServer()) {
            NotificationService.NotificationTestResult result = sendTestEmail(server.port(), true, false);

            assertFalse(result.success());
            List<String> commands = server.commands();
            assertTrue(commands.stream().noneMatch(c -> c.startsWith("AUTH") || c.startsWith("MAIL")),
                    commands.toString());
        }
    }

    @Test
    void tlsDisabledStillDeliversOverPlainSmtp() throws Exception {
        try (LoopbackSmtpServer server = new LoopbackSmtpServer()) {
            NotificationService.NotificationTestResult result = sendTestEmail(server.port(), false, false);

            assertTrue(result.success(), result.message());
            assertTrue(server.commands().contains("DATA"), server.commands().toString());
        }
    }

    @Test
    void implicitSslStartsWithATlsHandshakeEvenWhenStartTlsIsAlsoTicked() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Integer> firstByte = CompletableFuture.supplyAsync(() -> {
                try (Socket client = server.accept()) {
                    return client.getInputStream().read();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

            sendTestEmail(server.getLocalPort(), true, true);

            int tlsHandshakeRecord = 0x16;
            assertEquals(tlsHandshakeRecord, firstByte.get(10, TimeUnit.SECONDS));
        }
    }

    private NotificationService.NotificationTestResult sendTestEmail(int port, boolean useTls, boolean useSsl) {
        lenient().when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(settings.getSmtpHost()).thenReturn(InetAddress.getLoopbackAddress().getHostAddress());
        when(settings.getSmtpPort()).thenReturn(port);
        when(settings.getSmtpUsername()).thenReturn("mailer");
        when(settings.getSmtpPassword()).thenReturn("not-a-real-password");
        when(settings.isSmtpUseTls()).thenReturn(useTls);
        when(settings.isSmtpUseSsl()).thenReturn(useSsl);
        when(settings.getEmailFrom()).thenReturn("noreply@example.com");
        when(settings.getEmailTo()).thenReturn("admin@example.com");
        return new NotificationService(settings, messageSource, new RestTemplateBuilder()).sendTestEmail();
    }

    /** Accepts one connection, advertises AUTH but not STARTTLS, and records each command. */
    private static final class LoopbackSmtpServer implements AutoCloseable {
        private final ServerSocket socket;
        private final List<String> commands = new CopyOnWriteArrayList<>();

        LoopbackSmtpServer() throws IOException {
            socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(this::serve);
        }

        int port() {
            return socket.getLocalPort();
        }

        List<String> commands() {
            return commands;
        }

        private void serve() {
            try (Socket client = socket.accept();
                 BufferedReader in = new BufferedReader(
                         new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                 Writer out = new OutputStreamWriter(client.getOutputStream(), StandardCharsets.US_ASCII)) {
                reply(out, "220 localhost ESMTP");
                String line;
                while ((line = in.readLine()) != null) {
                    commands.add(line);
                    String verb = line.split(" ", 2)[0];
                    switch (verb) {
                        case "EHLO" -> reply(out, "250-localhost\r\n250 AUTH PLAIN LOGIN");
                        case "AUTH" -> reply(out, "235 accepted");
                        case "DATA" -> {
                            reply(out, "354 go ahead");
                            while ((line = in.readLine()) != null && !line.equals(".")) {
                                // message body
                            }
                            reply(out, "250 queued");
                        }
                        case "QUIT" -> {
                            reply(out, "221 bye");
                            return;
                        }
                        default -> reply(out, "250 ok");
                    }
                }
            } catch (IOException ignored) {
                // The client hanging up early is an expected outcome.
            }
        }

        private static void reply(Writer out, String response) throws IOException {
            out.write(response + "\r\n");
            out.flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
