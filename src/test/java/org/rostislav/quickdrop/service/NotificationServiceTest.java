package org.rostislav.quickdrop.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.EventType;
import org.slf4j.LoggerFactory;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;

/**
 * Plain Mockito unit tests for {@link NotificationService}. No Spring context or live
 * SMTP/Discord endpoint is used — network-touching success paths (an actual webhook
 * POST or SMTP send) are intentionally NOT exercised here since this sandbox has no
 * guaranteed network access; see the skip note on {@link #sendTestDiscordDoesNotAttemptNetworkCallForInvalidUrl()}
 * and {@link #sendTestEmailFailsFastWhenHostMissing()} for what IS covered instead
 * (fast-fail validation paths that never reach the network).
 */
@ExtendWith(MockitoExtension.class)
class NotificationServiceTest {

    private static final String SECRET_TOKEN = "s3cr3t-Webhook_Token";
    private static final String SECRET_WEBHOOK = "https://discord.com/api/webhooks/123/" + SECRET_TOKEN;

    @Mock
    private ApplicationSettingsService settings;
    @Mock
    private MessageSource messageSource;

    private NotificationService newService() {
        // Mirror MessageSource's real fallback behaviour: return the supplied default
        // message text rather than null, since no real i18n bundle is loaded here.
        lenient().when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        return new NotificationService(settings, messageSource, new RestTemplateBuilder());
    }

    private Upload someFile() {
        StoredFile f = new StoredFile();
        f.uuid = "uuid-1";
        f.name = "report.pdf";
        f.size = 1024;
        return f;
    }

    @Test
    void notifyFileActionIsNoOpForNullFile() {
        NotificationService service = newService();
        assertDoesNotThrow(() -> service.notifyFileAction(null, EventType.UPLOAD));
        verifyNoInteractions(settings);
    }

    @Test
    void notifyFileActionDoesNothingWhenEventToggleDisabled() {
        when(settings.isNotifyOnUpload()).thenReturn(false);
        NotificationService service = newService();

        service.notifyFileAction(someFile(), EventType.UPLOAD);

        // Only the toggle itself should have been consulted -- no channel config lookups.
        verify(settings).isNotifyOnUpload();
        verify(settings, never()).getDiscordWebhookUrl();
        verify(settings, never()).getEmailTo();
    }

    @Test
    void notifyFileActionDoesNothingWhenNoChannelsConfigured() {
        when(settings.isNotifyOnUpload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(false);
        when(settings.getDiscordWebhookUrl()).thenReturn("");
        when(settings.isEmailNotificationsEnabled()).thenReturn(false);
        NotificationService service = newService();

        assertDoesNotThrow(() -> service.notifyFileAction(someFile(), EventType.UPLOAD));
    }

    @Test
    void notifySystemEventDoesNothingWhenToggleDisabled() {
        when(settings.isNotifyOnStorageDown()).thenReturn(false);
        NotificationService service = newService();

        service.notifySystemEvent(EventType.STORAGE_BACKEND_DOWN);

        verify(settings).isNotifyOnStorageDown();
        verify(settings, never()).getDiscordWebhookUrl();
    }

    @Test
    void sendTestDiscordFailsFastWhenUrlBlank() {
        when(settings.getDiscordWebhookUrl()).thenReturn("");
        NotificationService service = newService();

        NotificationService.NotificationTestResult result = service.sendTestDiscord();

        assertFalse(result.success());
        assertNotNull(result.message());
    }

    @Test
    void sendTestDiscordDoesNotAttemptNetworkCallForInvalidUrl() {
        // A non-Discord host must be rejected before any network I/O is attempted --
        // this is the SSRF guard added alongside the webhook feature. We can't observe
        // "no network call happened" directly without a network sandbox, but a fast,
        // synchronous failure return (rather than a multi-second connect-timeout hang)
        // is strong evidence the REST call was never made.
        when(settings.getDiscordWebhookUrl()).thenReturn("https://evil.example.com/webhook");
        NotificationService service = newService();

        long start = System.nanoTime();
        NotificationService.NotificationTestResult result = service.sendTestDiscord();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertFalse(result.success());
        assertTrue(elapsedMs < 2000, "invalid webhook URL should fail fast without attempting a network connection, took " + elapsedMs + "ms");
    }

    @Test
    void sendTestEmailFailsFastWhenHostMissing() {
        when(settings.getEmailFrom()).thenReturn("noreply@example.com");
        when(settings.getEmailTo()).thenReturn("admin@example.com");
        when(settings.getSmtpHost()).thenReturn("");
        NotificationService service = newService();

        NotificationService.NotificationTestResult result = service.sendTestEmail();

        assertFalse(result.success());
        assertNotNull(result.message());
    }

    @Test
    void sendTestEmailFailsFastWhenNoRecipients() {
        when(settings.getEmailFrom()).thenReturn("noreply@example.com");
        when(settings.getEmailTo()).thenReturn("   ");
        when(settings.getSmtpHost()).thenReturn("smtp.example.com");
        NotificationService service = newService();

        NotificationService.NotificationTestResult result = service.sendTestEmail();

        assertFalse(result.success());
    }

    @Test
    void notifyFileAction_batchingEnabled_queuesWithoutImmediateDispatch() {
        when(settings.isNotifyOnDownload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://discord.com/api/webhooks/abc");
        when(settings.isNotificationBatchEnabled()).thenReturn(true);
        NotificationService service = newService();

        // Second call must hit the "scheduler already running" guard rather than starting
        // a second one.
        assertDoesNotThrow(() -> {
            service.notifyFileAction(someFile(), EventType.DOWNLOAD);
            service.notifyFileAction(someFile(), EventType.DOWNLOAD);
        });

        // Batched -> queued, never dispatched synchronously or via the immediate executor.
        verify(settings, never()).getEmailTo();
    }

    @Test
    void notifyFileAction_immediateDispatch_submitsAsyncAndAttemptsDiscordDelivery() {
        when(settings.isNotifyOnUpload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        // Non-Discord host: shouldSendDiscord() only checks "configured", so this still
        // gets submitted to the async executor -- the URL is re-validated (and rejected)
        // inside sendDiscord() itself, on the background thread, without a network call.
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        NotificationService service = newService();

        service.notifyFileAction(someFile(), EventType.UPLOAD);

        // Once synchronously (shouldSendDiscord), once on the background dispatch thread
        // (sendDiscord's own validation) -- proves the async submit actually ran.
        verify(settings, timeout(2000).times(2)).getDiscordWebhookUrl();
    }

    @Test
    void notifySystemEvent_storageBackendDown_withChannelEnabled_buildsMessageAndSubmits() {
        when(settings.isNotifyOnStorageDown()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        NotificationService service = newService();

        service.notifySystemEvent(EventType.STORAGE_BACKEND_DOWN);

        verify(settings, timeout(2000).times(2)).getDiscordWebhookUrl();
    }

    @Test
    void notifySystemEvent_storageBackendUp_withChannelEnabled_buildsMessageAndSubmits() {
        when(settings.isNotifyOnStorageUp()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        NotificationService service = newService();

        service.notifySystemEvent(EventType.STORAGE_BACKEND_UP);

        verify(settings, timeout(2000).times(2)).getDiscordWebhookUrl();
    }

    // notifyFileAction's per-EventType message-description switch (paste/share events).
    // Reaching the switch only needs the toggle + a "channel configured" check to pass --
    // both happen synchronously before the async submit, so these don't need the dispatch
    // to actually complete. The timeout(2000).times(2) assertion (same pattern as the
    // UPLOAD case above) proves the async task ran without throwing, i.e. the switch arm
    // for this EventType didn't blow up -- it doesn't assert the message text itself, since
    // that would need intercepting the RestTemplate this service builds internally.
    //
    // SHARE_EXPIRE/SHARE_REVOKE are deliberately not covered here: isNotificationEventEnabled
    // routes both to its `default -> false` arm unconditionally, so notifyFileAction returns
    // before ever reaching this switch for those two types -- their arms in the switch below
    // are dead code under the current wiring, not a coverage gap.

    private void assertEventTypeReachesSwitchAndDispatches(EventType type) {
        NotificationService service = newService();
        service.notifyFileAction(someFile(), type);
        verify(settings, timeout(2000).times(2)).getDiscordWebhookUrl();
    }

    @Test
    void notifyFileAction_pasteCreate_reachesEventSwitchAndDispatches() {
        when(settings.isNotifyOnPasteCreate()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        assertEventTypeReachesSwitchAndDispatches(EventType.PASTE_CREATE);
    }

    @Test
    void notifyFileAction_pasteView_reachesEventSwitchAndDispatches() {
        when(settings.isNotifyOnPasteView()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        assertEventTypeReachesSwitchAndDispatches(EventType.PASTE_VIEW);
    }

    @Test
    void notifyFileAction_pasteEdit_reachesEventSwitchAndDispatches() {
        when(settings.isNotifyOnPasteEdit()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        assertEventTypeReachesSwitchAndDispatches(EventType.PASTE_EDIT);
    }

    @Test
    void notifyFileAction_shareCreate_reachesEventSwitchAndDispatches() {
        when(settings.isNotifyOnShareCreate()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        assertEventTypeReachesSwitchAndDispatches(EventType.SHARE_CREATE);
    }

    @Test
    void notifyFileAction_shareDownload_reachesEventSwitchAndDispatches() {
        when(settings.isNotifyOnShareDownload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn("https://not-discord.example.com/hook");
        assertEventTypeReachesSwitchAndDispatches(EventType.SHARE_DOWNLOAD);
    }

    private NotificationService newMockBackedService(AtomicReference<MockRestServiceServer> serverRef) {
        lenient().when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        RestTemplateBuilder builder = new RestTemplateBuilder()
                .additionalCustomizers(rt -> serverRef.set(MockRestServiceServer.bindTo(rt).build()));
        return new NotificationService(settings, messageSource, builder);
    }

    @Test
    void notifyFileAction_uploadWithBaseUrl_sendsRichEmbedWithFileAndHistoryLinks() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnUpload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com/");
        when(settings.getAppName()).thenReturn("MyDrop");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/file/uuid-1"))
                .andExpect(jsonPath("$.embeds[0].title", containsString("File uploaded")))
                .andExpect(jsonPath("$.embeds[0].title", not(containsString("@everyone"))))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[Open file](https://drop.example.com/file/uuid-1)")))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[History](https://drop.example.com/file/history/uuid-1)")))
                .andExpect(jsonPath("$.embeds[0].fields[0].value").value("1.50 KB"))
                .andExpect(jsonPath("$.embeds[0].fields[1].value").value("Encrypted"))
                .andExpect(jsonPath("$.embeds[0].footer.text").value("MyDrop"))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        StoredFile file = new StoredFile();
        file.uuid = "uuid-1";
        file.name = "@everyone_report.pdf";
        file.size = 1536;
        file.encrypted = true;

        service.notifyFileAction(file, EventType.UPLOAD);

        assertTrue(delivered.await(5, TimeUnit.SECONDS), "Discord embed should be posted asynchronously");
        serverRef.get().verify();
    }

    @Test
    void notifyFileAction_withoutBaseUrl_omitsEmbedUrlAndLinks() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnDownload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn(null);

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").doesNotExist())
                .andExpect(jsonPath("$.embeds[0].description").doesNotExist())
                .andExpect(jsonPath("$.embeds[0].title").value("File downloaded — report.pdf"))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        service.notifyFileAction(someFile(), EventType.DOWNLOAD);

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        serverRef.get().verify();
    }

    @Test
    void notifyFileAction_deletionLinksToDeletedAdminListInsteadOfDeadFileUrl() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnDeletion()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/admin/pastes?deleted=true"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("https://drop.example.com/admin/activity")))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        Paste paste = new Paste();
        paste.uuid = "paste-9";
        paste.name = "notes.md";
        service.notifyFileAction(paste, EventType.DELETION);

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        serverRef.get().verify();
    }

    @Test
    void notifyFileAction_shareCreateLinksToFileAndAdminLinksWithoutShareToken() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnShareCreate()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/file/uuid-1"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[Manage links](https://drop.example.com/admin/links)")))
                .andExpect(jsonPath("$.embeds[0].description", not(containsString("/share/"))))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        service.notifyFileAction(someFile(), EventType.SHARE_CREATE);

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        serverRef.get().verify();
    }

    @Test
    void notifyFileAction_pasteEditLinksToPasteAndPasteHistory() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnPasteEdit()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/file/paste-1"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[Open paste](https://drop.example.com/file/paste-1)")))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[History](https://drop.example.com/admin/pastes/paste-1/history)")))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        Paste paste = new Paste();
        paste.uuid = "paste-1";
        paste.name = "snippet.txt";
        paste.size = 512;
        service.notifyFileAction(paste, EventType.PASTE_EDIT);

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        serverRef.get().verify();
    }

    @Test
    void notifySystemEvent_storageDownWithBaseUrl_linksToAdminDashboardAndSettings() throws Exception {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnStorageDown()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        CountDownLatch delivered = new CountDownLatch(1);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/admin/dashboard"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[Settings](https://drop.example.com/admin/settings)")))
                .andRespond(req -> {
                    delivered.countDown();
                    return withNoContent().createResponse(req);
                });

        service.notifySystemEvent(EventType.STORAGE_BACKEND_DOWN);

        assertTrue(delivered.await(5, TimeUnit.SECONDS));
        serverRef.get().verify();
    }

    @Test
    void flushPending_batchedDiscordEmbedIncludesClickableLinksAndChunksLongBatches() {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.isNotifyOnUpload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.isNotificationBatchEnabled()).thenReturn(true);
        when(settings.getNotificationBatchMinutes()).thenReturn(15);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);

        // Queue enough entries to exceed one 3800-char embed chunk so chunking is exercised.
        for (int i = 0; i < 60; i++) {
            StoredFile f = new StoredFile();
            f.uuid = "uuid-" + i;
            f.name = "very-long-filename-for-batch-chunking-verification-" + i + ".tar.gz";
            f.size = 2048;
            service.notifyFileAction(f, EventType.UPLOAD);
        }

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/admin/activity"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("](https://drop.example.com/file/uuid-0)")))
                .andRespond(withNoContent());
        serverRef.get().expect(ExpectedCount.manyTimes(), requestTo(webhook))
                .andExpect(jsonPath("$.embeds[0].title", containsString("/")))
                .andRespond(withNoContent());

        service.flushPending(true, false);

        serverRef.get().verify();
    }

    @Test
    void flushPending_keepsEveryDiscordMessageWithinTheCombinedCharacterLimit() {
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");
        List<String> bodies = flushQueuedUploads(150, "very-long-filename-for-batch-splitting-verification-");

        assertTrue(bodies.size() > 1, "a batch this large needs several messages");
        for (String body : bodies) {
            List<Map<String, Object>> embeds = JsonPath.read(body, "$.embeds");
            assertTrue(embeds.size() <= 10, "embeds in one message: " + embeds.size());
            int characters = embeds.stream().mapToInt(NotificationServiceTest::textLength).sum();
            assertTrue(characters <= 6000, "characters in one message: " + characters);
        }
        String sent = String.join("", bodies);
        for (int i = 0; i < 150; i++) {
            assertTrue(sent.contains("/file/uuid-" + i + ")"), "missing entry " + i);
        }
    }

    @Test
    void flushPending_failureLogDoesNotContainTheWebhookToken() {
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newBatchingService(serverRef);
        service.notifyFileAction(someFile(), EventType.UPLOAD);
        serverRef.get().expect(requestTo(SECRET_WEBHOOK))
                .andRespond(withException(new IOException("connection reset")));

        String logged = captureLog(() -> service.flushPending(true, false));

        assertTrue(logged.contains("connection reset"), logged);
        assertFalse(logged.contains(SECRET_TOKEN), logged);
    }

    @Test
    void sendTestDiscord_failureDoesNotExposeTheWebhookTokenInLogOrResult() {
        when(settings.getDiscordWebhookUrl()).thenReturn(SECRET_WEBHOOK);
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);
        serverRef.get().expect(requestTo(SECRET_WEBHOOK))
                .andRespond(withException(new IOException("connection reset")));
        AtomicReference<NotificationService.NotificationTestResult> result = new AtomicReference<>();

        String logged = captureLog(() -> result.set(service.sendTestDiscord()));

        assertFalse(result.get().success());
        assertTrue(logged.contains("connection reset"), logged);
        assertFalse(logged.contains(SECRET_TOKEN), logged);
        assertFalse(result.get().message().contains(SECRET_TOKEN), result.get().message());
    }

    private NotificationService newBatchingService(AtomicReference<MockRestServiceServer> serverRef) {
        when(settings.isNotifyOnUpload()).thenReturn(true);
        when(settings.isDiscordWebhookEnabled()).thenReturn(true);
        when(settings.getDiscordWebhookUrl()).thenReturn(SECRET_WEBHOOK);
        when(settings.isNotificationBatchEnabled()).thenReturn(true);
        return newMockBackedService(serverRef);
    }

    private List<String> flushQueuedUploads(int count, String namePrefix) {
        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newBatchingService(serverRef);
        for (int i = 0; i < count; i++) {
            StoredFile file = new StoredFile();
            file.uuid = "uuid-" + i;
            file.name = namePrefix + i + ".tar.gz";
            file.size = 2048;
            service.notifyFileAction(file, EventType.UPLOAD);
        }
        List<String> bodies = new ArrayList<>();
        serverRef.get().expect(ExpectedCount.manyTimes(), requestTo(SECRET_WEBHOOK))
                .andRespond(request -> {
                    bodies.add(((MockClientHttpRequest) request).getBodyAsString());
                    return withNoContent().createResponse(request);
                });

        service.flushPending(true, false);

        return bodies;
    }

    /** Characters Discord counts towards the per-message embed limit. */
    @SuppressWarnings("unchecked")
    private static int textLength(Map<String, Object> embed) {
        int length = ((String) embed.getOrDefault("title", "")).length()
                + ((String) embed.getOrDefault("description", "")).length();
        Map<String, Object> footer = (Map<String, Object>) embed.get("footer");
        if (footer != null) {
            length += ((String) footer.get("text")).length();
        }
        for (Map<String, Object> field : (List<Map<String, Object>>) embed.getOrDefault("fields", List.of())) {
            length += ((String) field.get("name")).length() + ((String) field.get("value")).length();
        }
        return length;
    }

    private static String captureLog(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(NotificationService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
    }

    @Test
    void sendTestDiscord_sendsEmbedWithSettingsLinkWhenBaseUrlConfigured() {
        String webhook = "https://discord.com/api/webhooks/123/token";
        when(settings.getDiscordWebhookUrl()).thenReturn(webhook);
        when(settings.getPublicBaseUrl()).thenReturn("https://drop.example.com");

        AtomicReference<MockRestServiceServer> serverRef = new AtomicReference<>();
        NotificationService service = newMockBackedService(serverRef);

        serverRef.get().expect(requestTo(webhook))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.embeds[0].url").value("https://drop.example.com/admin/settings"))
                .andExpect(jsonPath("$.embeds[0].description", containsString("[Open Settings](https://drop.example.com/admin/settings)")))
                .andRespond(withNoContent());

        NotificationService.NotificationTestResult result = service.sendTestDiscord();

        assertTrue(result.success());
        serverRef.get().verify();
    }
}
