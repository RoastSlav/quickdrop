package org.rostislav.quickdrop.service;

import jakarta.mail.internet.MimeMessage;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

import static org.rostislav.quickdrop.util.DataValidator.safeString;

/**
 * Sends Discord webhook (rich embed) and SMTP email notifications for file, paste,
 * share, and storage health events.
 *
 * <p>When {@code publicBaseUrl} is configured in application settings, notifications include
 * clickable links to the relevant file, paste, history, or admin page. When unset, links are
 * omitted gracefully so existing setups continue working unchanged.
 *
 * <p>Two delivery modes are supported, selected at runtime from application settings:
 * <ul>
 *   <li><strong>Immediate</strong> — each event is dispatched asynchronously on virtual
 *       threads ({@code notification-dispatch}).</li>
 *   <li><strong>Batched</strong> — events are queued and flushed together once per
 *       configured interval on the {@code notification-batch-flush} executor.</li>
 * </ul>
 */
@Service
public class NotificationService {
    private static final Logger logger = LoggerFactory.getLogger(NotificationService.class);
    private static final long DEFAULT_FLUSH_POLL_SECONDS = 60;

    private static final int COLOR_SUCCESS = 0x22C55E;
    private static final int COLOR_INFO = 0x3B82F6;
    private static final int COLOR_WARNING = 0xF59E0B;
    private static final int COLOR_DANGER = 0xEF4444;

    private static final int MAX_EMBED_TITLE = 256;
    private static final int MAX_EMBED_DESCRIPTION = 3800;
    private static final int MAX_EMBEDS_PER_MESSAGE = 10;
    private static final int MAX_MESSAGE_EMBED_CHARS = 6000;
    private static final Pattern HTTP_URL = Pattern.compile("(?i)https?://[^\\s\"]+");

    private final ApplicationSettingsService applicationSettingsService;
    private final MessageSource messageSource;
    /**
     * Built from the Spring-managed {@link RestTemplateBuilder} (rather than constructed
     * directly) so it picks up the app-wide {@code HttpClientSettings}, including the
     * {@link org.rostislav.quickdrop.config.HttpClientConfig#outboundHttpClientAddressFilter()}
     * SSRF filter -- a hand-built {@code RestTemplate} would bypass that auto-configuration.
     */
    private final RestTemplate restTemplate;
    private final BlockingDeque<NotificationEntry> pendingEntries =
            new LinkedBlockingDeque<>(10_000);
    private final Object schedulerLock = new Object();
    // Virtual-thread-per-task, not a single thread: notifications are independent and
    // order-insensitive, so a burst can dispatch concurrently instead of queuing behind
    // whichever one is blocked on a slow network call.
    private final ExecutorService notificationExecutor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("notification-dispatch-", 0).factory());
    private volatile long lastFlushEpochMillis = System.currentTimeMillis();
    private ScheduledExecutorService scheduler;

    public NotificationService(ApplicationSettingsService applicationSettingsService, MessageSource messageSource,
                               RestTemplateBuilder restTemplateBuilder) {
        this.applicationSettingsService = applicationSettingsService;
        this.messageSource = messageSource;
        this.restTemplate = restTemplateBuilder
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Returns {@code true} if the per-event notification toggle for {@code type} is enabled.
     * System-only events ({@code SHARE_EXPIRE}, {@code SHARE_REVOKE}) are always silent.
     */
    private boolean isNotificationEventEnabled(EventType type) {
        return switch (type) {
            case UPLOAD -> applicationSettingsService.isNotifyOnUpload();
            case DOWNLOAD -> applicationSettingsService.isNotifyOnDownload();
            case RENEWAL -> applicationSettingsService.isNotifyOnRenewal();
            case DELETION -> applicationSettingsService.isNotifyOnDeletion();
            case SHARE_CREATE -> applicationSettingsService.isNotifyOnShareCreate();
            case SHARE_DOWNLOAD -> applicationSettingsService.isNotifyOnShareDownload();
            case PASTE_CREATE -> applicationSettingsService.isNotifyOnPasteCreate();
            case PASTE_VIEW -> applicationSettingsService.isNotifyOnPasteView();
            case PASTE_EDIT -> applicationSettingsService.isNotifyOnPasteEdit();
            case STORAGE_BACKEND_DOWN -> applicationSettingsService.isNotifyOnStorageDown();
            case STORAGE_BACKEND_UP -> applicationSettingsService.isNotifyOnStorageUp();
            // SHARE_EXPIRE, SHARE_REVOKE, all ADMIN_*, STARTUP, SHUTDOWN are always silent
            default -> false;
        };
    }

    /**
     * Sends (or enqueues, if batching is enabled) a notification for a file, paste, or share event.
     *
     * <p>Does nothing if the per-event toggle is off, both Discord and email notifications
     * are disabled, or no channels are configured.
     *
     * @param file the upload that triggered the event; ignored if {@code null}
     * @param type the event type (upload, download, deletion, renewal, paste/share events)
     */
    public void notifyFileAction(Upload file, EventType type) {
        if (file == null) {
            return;
        }

        if (!isNotificationEventEnabled(type)) {
            return;
        }

        boolean shouldSendDiscord = shouldSendDiscord();
        boolean shouldSendEmail = shouldSendEmail();

        if (!shouldSendDiscord && !shouldSendEmail) {
            return;
        }

        String baseUrl = resolveBaseUrl();
        NotificationEntry entry = buildFileEntry(file, type, baseUrl);

        if (shouldUseBatching(shouldSendDiscord, shouldSendEmail)) {
            if (!pendingEntries.offer(entry)) {
                logger.warn("Notification queue full — discarding notification.");
            }
            startSchedulerIfNeeded(shouldSendDiscord, shouldSendEmail);
            return;
        }

        Map<String, Object> discordEmbed = shouldSendDiscord ? buildFileEmbed(file, type, baseUrl) : null;

        // Keep file actions responsive even when external notification endpoints are slow.
        notificationExecutor.submit(() -> {
            if (shouldSendDiscord) {
                sendDiscordEmbeds(List.of(discordEmbed));
            }

            if (shouldSendEmail) {
                sendEmail(entry.emailEvent(), entry.emailSummary(), entry.emailDetails());
            }
        });
    }

    /**
     * Sends a system-level notification (no file context) for storage health events.
     * Respects the per-event toggles and configured channels.
     */
    public void notifySystemEvent(EventType type) {
        if (!isNotificationEventEnabled(type)) return;
        boolean sendDiscord = shouldSendDiscord();
        boolean sendEmail = shouldSendEmail();
        if (!sendDiscord && !sendEmail) return;

        String baseUrl = resolveBaseUrl();
        String title = switch (type) {
            case STORAGE_BACKEND_DOWN -> "Storage backend unreachable";
            case STORAGE_BACKEND_UP -> "Storage backend restored";
            default -> type.name();
        };
        String message = switch (type) {
            case STORAGE_BACKEND_DOWN ->
                    "Storage backend is unreachable. Uploads and downloads are disabled until the connection is restored.";
            case STORAGE_BACKEND_UP -> "Storage backend is reachable again. Service has been restored.";
            default -> type.name();
        };

        Map<String, Object> embed = sendDiscord ? buildSystemEmbed(type, title, message, baseUrl) : null;
        String emailDetails = baseUrl != null ? "Admin dashboard: " + baseUrl + "/admin/dashboard" : "";

        notificationExecutor.submit(() -> {
            if (sendDiscord) sendDiscordEmbeds(List.of(embed));
            if (sendEmail) sendEmail(type.name().toLowerCase(Locale.ROOT), message, emailDetails);
        });
    }

    private NotificationEntry buildFileEntry(Upload file, EventType type, String baseUrl) {
        String eventVerb = eventVerb(type);
        String primaryUrl = resolvePrimaryUrl(file, type, baseUrl);
        String kind = file.isPaste() ? "Paste" : "File";
        String safeName = safeString(file.name);
        String uuid = safeString(file.uuid);

        String emailSummary = kind + " '" + safeName + "' (" + uuid + ") was " + eventVerb + ".";
        StringBuilder details = new StringBuilder();
        if (type == EventType.UPLOAD || type == EventType.PASTE_CREATE || type == EventType.PASTE_EDIT) {
            details.append("Size: ").append(FileUtils.formatFileSize(file.size));
        }
        if (primaryUrl != null) {
            if (!details.isEmpty()) {
                details.append('\n');
            }
            details.append("Link: ").append(primaryUrl);
        }

        return new NotificationEntry(type, eventVerb, safeName, uuid, file.size, primaryUrl, emailSummary, details.toString());
    }

    private Map<String, Object> buildFileEmbed(Upload file, EventType type, String baseUrl) {
        String safeName = safeString(file.name);
        String uuid = safeString(file.uuid);
        String primaryUrl = resolvePrimaryUrl(file, type, baseUrl);
        String linksLine = buildDiscordLinksLine(file, type, baseUrl);

        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", truncate(eventTitle(type, file.isPaste()) + " — " + escapeDiscord(safeName), MAX_EMBED_TITLE));
        if (primaryUrl != null) {
            embed.put("url", primaryUrl);
        }
        embed.put("color", eventColor(type));
        if (linksLine != null) {
            embed.put("description", linksLine);
        }

        List<Map<String, Object>> fields = new ArrayList<>();
        if (type == EventType.UPLOAD || type == EventType.PASTE_CREATE || type == EventType.PASTE_EDIT) {
            fields.add(embedField("Size", FileUtils.formatFileSize(file.size), true));
        }
        if (type == EventType.UPLOAD || type == EventType.PASTE_CREATE || type == EventType.PASTE_EDIT || type == EventType.SHARE_CREATE) {
            fields.add(embedField("Access", describeAccess(file), true));
        }
        if ((type == EventType.UPLOAD || type == EventType.PASTE_CREATE || type == EventType.RENEWAL) && file.keepIndefinitely) {
            fields.add(embedField("Retention", "Keep indefinitely", true));
        }
        if (!uuid.isBlank()) {
            fields.add(embedField("ID", "`" + uuid + "`", false));
        }
        if (!fields.isEmpty()) {
            embed.put("fields", fields);
        }

        embed.put("footer", Map.of("text", resolveAppName()));
        embed.put("timestamp", Instant.now().toString());
        return embed;
    }

    private Map<String, Object> buildSystemEmbed(EventType type, String title, String message, String baseUrl) {
        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", truncate(title, MAX_EMBED_TITLE));
        embed.put("color", eventColor(type));

        String description = message;
        if (baseUrl != null) {
            String dashboardUrl = baseUrl + "/admin/dashboard";
            String settingsUrl = baseUrl + "/admin/settings";
            embed.put("url", dashboardUrl);
            description = message + "\n\n[Admin Dashboard](" + dashboardUrl + ") • [Settings](" + settingsUrl + ")";
        }
        embed.put("description", description);
        embed.put("footer", Map.of("text", resolveAppName()));
        embed.put("timestamp", Instant.now().toString());
        return embed;
    }

    private String resolvePrimaryUrl(Upload file, EventType type, String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String uuid = safeString(file.uuid).trim();
        return switch (type) {
            case DELETION -> baseUrl + (file.isPaste() ? "/admin/pastes?deleted=true" : "/admin/files?deleted=true");
            case UPLOAD, DOWNLOAD, RENEWAL, SHARE_CREATE, SHARE_DOWNLOAD, PASTE_CREATE, PASTE_VIEW, PASTE_EDIT ->
                    uuid.isEmpty() ? null : baseUrl + "/file/" + uuid;
            default -> null;
        };
    }

    /**
     * Builds the compact quick-links bar shown inside a Discord embed description.
     * Deliberately omits raw share tokens or encryption key fragments ({@code /share/{token}#key=...})
     * so bearer/decryption secrets are never posted into chat history.
     */
    private String buildDiscordLinksLine(Upload file, EventType type, String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        String uuid = safeString(file.uuid).trim();
        return switch (type) {
            case UPLOAD, DOWNLOAD, RENEWAL -> uuid.isEmpty() ? null
                    : "[Open file](" + baseUrl + "/file/" + uuid + ") • [History](" + baseUrl + "/file/history/" + uuid + ")";
            case DELETION -> "[Deleted " + (file.isPaste() ? "pastes" : "files") + "]("
                    + baseUrl + (file.isPaste() ? "/admin/pastes?deleted=true" : "/admin/files?deleted=true")
                    + ") • [Activity log](" + baseUrl + "/admin/activity)";
            case SHARE_CREATE, SHARE_DOWNLOAD -> uuid.isEmpty() ? "[Manage links](" + baseUrl + "/admin/links)"
                    : "[Open file](" + baseUrl + "/file/" + uuid + ") • [Manage links](" + baseUrl + "/admin/links)";
            case PASTE_CREATE, PASTE_VIEW, PASTE_EDIT -> uuid.isEmpty() ? null
                    : "[Open paste](" + baseUrl + "/file/" + uuid + ") • [History](" + baseUrl + "/admin/pastes/" + uuid + "/history)";
            default -> null;
        };
    }

    private String eventVerb(EventType type) {
        return switch (type) {
            case UPLOAD -> "uploaded";
            case DOWNLOAD -> "downloaded";
            case RENEWAL -> "renewed";
            case DELETION -> "deleted";
            case PASTE_CREATE -> "created (paste)";
            case PASTE_VIEW -> "viewed (paste)";
            case PASTE_EDIT -> "edited (paste)";
            case SHARE_CREATE -> "share link created";
            case SHARE_DOWNLOAD -> "downloaded via share link";
            case SHARE_EXPIRE -> "share link expired";
            case SHARE_REVOKE -> "share link revoked";
            default -> "";
        };
    }

    private String eventTitle(EventType type, boolean paste) {
        return switch (type) {
            case UPLOAD -> "File uploaded";
            case DOWNLOAD -> paste ? "Paste downloaded" : "File downloaded";
            case RENEWAL -> paste ? "Paste renewed" : "File renewed";
            case DELETION -> paste ? "Paste deleted" : "File deleted";
            case PASTE_CREATE -> "Paste created";
            case PASTE_VIEW -> "Paste viewed";
            case PASTE_EDIT -> "Paste edited";
            case SHARE_CREATE -> "Share link created";
            case SHARE_DOWNLOAD -> "Downloaded via share link";
            default -> type.name();
        };
    }

    private String batchActionLabel(EventType type) {
        return switch (type) {
            case UPLOAD -> "Uploaded";
            case DOWNLOAD -> "Downloaded";
            case RENEWAL -> "Renewed";
            case DELETION -> "Deleted";
            case PASTE_CREATE -> "Paste created";
            case PASTE_VIEW -> "Paste viewed";
            case PASTE_EDIT -> "Paste edited";
            case SHARE_CREATE -> "Share link created";
            case SHARE_DOWNLOAD -> "Share download";
            default -> type.name();
        };
    }

    private int eventColor(EventType type) {
        return switch (type) {
            case UPLOAD, PASTE_CREATE, STORAGE_BACKEND_UP -> COLOR_SUCCESS;
            case PASTE_EDIT -> COLOR_WARNING;
            case DELETION, STORAGE_BACKEND_DOWN -> COLOR_DANGER;
            default -> COLOR_INFO;
        };
    }

    private String describeAccess(Upload file) {
        if (file.encrypted) {
            return "Encrypted";
        }
        if (file.passwordHash != null && !file.passwordHash.isBlank()) {
            return file.isEditOnly() ? "Edit-protected" : "Password-protected";
        }
        return "Public";
    }

    private Map<String, Object> embedField(String name, String value, boolean inline) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        field.put("value", value);
        field.put("inline", inline);
        return field;
    }

    private String resolveBaseUrl() {
        String raw = applicationSettingsService.getPublicBaseUrl();
        String normalized = ApplicationSettingsService.normalizePublicBaseUrl(raw);
        return (normalized == null || normalized.isEmpty()) ? null : normalized;
    }

    private String resolveAppName() {
        String appName = applicationSettingsService.getAppName();
        return (appName == null || appName.isBlank()) ? "QuickDrop" : appName;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen - 1) + "…";
    }

    /**
     * Returns {@code true} if the email-to list contains at least one non-blank address.
     */
    private boolean hasEmailRecipients() {
        String emailTo = safeString(applicationSettingsService.getEmailTo());
        if (emailTo.isBlank()) {
            return false;
        }
        return Arrays.stream(emailTo.split(","))
                .map(String::trim)
                .anyMatch(s -> !s.isEmpty());
    }

    /**
     * Returns {@code true} only when {@code url} is an {@code https://} URL pointing at a
     * Discord-owned domain ({@code discord.com} or {@code discordapp.com} and their subdomains).
     * Rejects {@code null}, blank, non-HTTPS, and any other hostname to prevent SSRF.
     */
    private boolean isValidDiscordWebhookUrl(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            java.net.URI uri = new java.net.URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme)) return false;
            if (host == null) return false;
            return host.equals("discord.com") || host.endsWith(".discord.com")
                    || host.equals("discordapp.com") || host.endsWith(".discordapp.com");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Escapes Discord Markdown special characters and neutralises {@code @everyone} / {@code @here}
     * pings by inserting a zero-width space after the {@code @} sign.
     *
     * @param text the raw text to escape; {@code null} returns an empty string
     */
    private String escapeDiscord(String text) {
        if (text == null) return "";
        text = text.replace("@everyone", "@\u200Beveryone").replace("@here", "@\u200Bhere");
        return text.replaceAll("([*_`~|>\\\\\\[\\]])", "\\\\$1");
    }

    /** Escapes text used as the label inside a Discord Markdown {@code [label](url)} link. */
    private String escapeDiscordLinkLabel(String text) {
        return escapeDiscord(text).replace("(", "\\(").replace(")", "\\)");
    }

    /**
     * Posts one or more embeds to the configured Discord webhook URL, split into as many
     * messages as Discord's per-message limits require. Failures are logged as warnings and
     * do not propagate.
     */
    private void sendDiscordEmbeds(List<Map<String, Object>> embeds) {
        if (embeds == null || embeds.isEmpty()) {
            return;
        }
        String webhookUrl = safeString(applicationSettingsService.getDiscordWebhookUrl());
        if (!isValidDiscordWebhookUrl(webhookUrl)) {
            logger.warn("Discord notification blocked: URL failed validation — must be https://discord.com or https://discordapp.com");
            return;
        }
        for (List<Map<String, Object>> batch : splitIntoMessages(embeds)) {
            try {
                restTemplate.postForEntity(webhookUrl, Map.of("embeds", batch), Void.class);
            } catch (Exception e) {
                logger.warn("Discord notification failed: {}", redactUrls(e.getMessage()));
            }
        }
    }

    private static List<List<Map<String, Object>>> splitIntoMessages(List<Map<String, Object>> embeds) {
        List<List<Map<String, Object>>> messages = new ArrayList<>();
        List<Map<String, Object>> current = new ArrayList<>();
        int currentLength = 0;
        for (Map<String, Object> embed : embeds) {
            int length = embedTextLength(embed);
            if (!current.isEmpty()
                    && (current.size() == MAX_EMBEDS_PER_MESSAGE || currentLength + length > MAX_MESSAGE_EMBED_CHARS)) {
                messages.add(current);
                current = new ArrayList<>();
                currentLength = 0;
            }
            current.add(embed);
            currentLength += length;
        }
        if (!current.isEmpty()) {
            messages.add(current);
        }
        return messages;
    }

    /** Counts the embed text that Discord sums against its per-message character limit. */
    private static int embedTextLength(Map<String, Object> embed) {
        int length = textLength(embed.get("title")) + textLength(embed.get("description"));
        if (embed.get("footer") instanceof Map<?, ?> footer) {
            length += textLength(footer.get("text"));
        }
        if (embed.get("fields") instanceof List<?> fields) {
            for (Object field : fields) {
                if (field instanceof Map<?, ?> values) {
                    length += textLength(values.get("name")) + textLength(values.get("value"));
                }
            }
        }
        return length;
    }

    private static int textLength(Object value) {
        return value instanceof String text ? text.length() : 0;
    }

    /** HTTP client errors quote the request URL, and a webhook URL contains its secret token. */
    private static String redactUrls(String message) {
        return message == null ? null : HTTP_URL.matcher(message).replaceAll("[URL redacted]");
    }

    /**
     * Sends a test message to the configured Discord webhook and returns the result.
     *
     * @return a {@link NotificationTestResult} indicating success or failure with a localised message
     */
    public NotificationTestResult sendTestDiscord() {
        String url = safeString(applicationSettingsService.getDiscordWebhookUrl());
        if (url.isBlank()) {
            return NotificationTestResult.failure(messageSource.getMessage("page.settings.notifications.discord.missingUrl", null, "Discord webhook URL is not configured.", LocaleContextHolder.getLocale()));
        }

        if (!isValidDiscordWebhookUrl(url)) {
            logger.warn("Discord test notification blocked: URL failed validation — must be https://discord.com or https://discordapp.com");
            return NotificationTestResult.failure(messageSource.getMessage("page.settings.notifications.discord.invalidUrl", null, "Discord webhook URL is invalid. Only https://discord.com and https://discordapp.com URLs are allowed.", LocaleContextHolder.getLocale()));
        }

        String appName = resolveAppName();
        String baseUrl = resolveBaseUrl();
        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", truncate(appName + " notification test", MAX_EMBED_TITLE));
        embed.put("color", COLOR_INFO);
        String description = "Discord webhook notifications are working.";
        if (baseUrl != null) {
            String settingsUrl = baseUrl + "/admin/settings";
            embed.put("url", settingsUrl);
            description += "\n\n[Open Settings](" + settingsUrl + ")";
        }
        embed.put("description", description);
        embed.put("footer", Map.of("text", appName));
        embed.put("timestamp", Instant.now().toString());

        try {
            restTemplate.postForEntity(url, Map.of("embeds", List.of(embed)), Void.class);
            return NotificationTestResult.success(messageSource.getMessage("page.settings.notifications.discord.success", null, "Discord test notification sent.", LocaleContextHolder.getLocale()));
        } catch (Exception e) {
            String reason = redactUrls(e.getMessage());
            logger.warn("Discord test notification failed: {}", reason);
            String errorMsg = messageSource.getMessage("page.settings.notifications.discord.failed", new Object[]{summarizeReason(reason)}, "Discord test failed: " + summarizeReason(reason), LocaleContextHolder.getLocale());
            return NotificationTestResult.failure(errorMsg);
        }
    }

    /**
     * Sends an email notification via the configured SMTP settings.
     * Failures are logged as warnings and do not propagate.
     *
     * @param event   human-readable event label (e.g. "uploaded")
     * @param summary one-line event summary for the email body
     * @param details additional details appended after the summary (may be empty)
     */
    private void sendEmail(String event, String summary, String details) {
        try {
            JavaMailSenderImpl mailSender = resolveMailSender();
            String from = safeString(applicationSettingsService.getEmailFrom());
            String[] recipients = parseRecipients();
            if (mailSender == null || from.isBlank() || recipients.length == 0) {
                return;
            }

            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false);
            helper.setFrom(from);
            helper.setTo(recipients);
            helper.setSubject("QuickDrop file " + event);
            helper.setText(details.isBlank() ? summary : summary + "\n\n" + details);

            mailSender.send(message);
        } catch (Exception e) {
            logger.warn("Email notification failed: {}", e.getMessage());
        }
    }

    /**
     * Sends a test email via the current SMTP settings and returns the result.
     *
     * @return a {@link NotificationTestResult} indicating success or failure with a localised message
     */
    public NotificationTestResult sendTestEmail() {
        try {
            JavaMailSenderImpl mailSender = resolveMailSender();
            String from = safeString(applicationSettingsService.getEmailFrom());
            String[] recipients = parseRecipients();
            if (mailSender == null || from.isBlank() || recipients.length == 0) {
                return NotificationTestResult.failure(messageSource.getMessage("page.settings.notifications.email.incomplete", null, "Email settings incomplete (host/from/recipients).", LocaleContextHolder.getLocale()));
            }

            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false);
            helper.setFrom(from);
            helper.setTo(recipients);
            helper.setSubject("QuickDrop test email");
            helper.setText("This is a QuickDrop notification test email. If you see this, SMTP settings are working.");

            mailSender.send(message);
            return NotificationTestResult.success(messageSource.getMessage("page.settings.notifications.email.success", null, "Email test notification sent.", LocaleContextHolder.getLocale()));
        } catch (Exception e) {
            logger.warn("Email test notification failed: {}", e.getMessage());
            String errorMsg = messageSource.getMessage("page.settings.notifications.email.failed", new Object[]{summarizeReason(e.getMessage())}, "Email test failed: " + summarizeReason(e.getMessage()), LocaleContextHolder.getLocale());
            return NotificationTestResult.failure(errorMsg);
        }
    }

    /**
     * Truncates and sanitises an exception message for display in user-facing error strings.
     *
     * @return a single-line string no longer than 160 characters
     */
    private String summarizeReason(String message) {
        if (message == null || message.isBlank()) {
            return "unexpected error";
        }
        String clean = message.replaceAll("[\r\n]+", " ").strip();
        if (clean.length() > 160) {
            clean = clean.substring(0, 160) + "…";
        }
        return clean;
    }

    /**
     * Called by the batch scheduler to decide whether queued messages should be flushed.
     */
    private void flushBatchIfDue() {
        try {
            boolean sendDiscord = shouldSendDiscord();
            boolean sendEmail = shouldSendEmail();

            if (!shouldUseBatching(sendDiscord, sendEmail)) {
                stopSchedulerIfIdle();
                flushPending(sendDiscord, sendEmail);
                return;
            }

            Integer intervalMinutes = applicationSettingsService.getNotificationBatchMinutes();
            if (intervalMinutes == null || intervalMinutes < 1) {
                flushPending(sendDiscord, sendEmail);
                return;
            }

            long now = System.currentTimeMillis();
            if (now - lastFlushEpochMillis >= TimeUnit.MINUTES.toMillis(intervalMinutes)) {
                flushPending(sendDiscord, sendEmail);
            }
        } catch (Exception e) {
            logger.warn("Batch flush failed: {}", e.getMessage());
        }
    }

    /**
     * Atomically drains all queued notification entries into a list.
     *
     * @return drained entries in arrival order
     */
    private List<NotificationEntry> drainPendingEntries() {
        List<NotificationEntry> drained = new ArrayList<>();
        NotificationEntry entry;
        while ((entry = pendingEntries.poll()) != null) {
            drained.add(entry);
        }
        return drained;
    }

    /**
     * Flushes all pending entries as a batched notification.
     * Updates {@link #lastFlushEpochMillis} so the interval resets after each flush.
     */
    void flushPending(boolean sendDiscord, boolean sendEmail) {
        List<NotificationEntry> drained = drainPendingEntries();
        if (drained.isEmpty()) {
            return;
        }

        lastFlushEpochMillis = System.currentTimeMillis();

        String intervalLabel = Optional.ofNullable(applicationSettingsService.getNotificationBatchMinutes())
                .map(Object::toString)
                .orElse("?");
        String header = "Batched notifications (last " + intervalLabel + " minutes)";

        if (sendDiscord) {
            sendDiscordEmbeds(buildBatchEmbeds(header, drained));
        }

        if (sendEmail) {
            List<String> emailBlocks = drained.stream()
                    .map(e -> e.emailDetails().isBlank() ? e.emailSummary() : e.emailSummary() + "\n" + e.emailDetails())
                    .toList();
            String content = header + ":\n\n" + String.join("\n\n", emailBlocks);
            sendEmail("batch", content, "");
        }
    }

    private List<Map<String, Object>> buildBatchEmbeds(String header, List<NotificationEntry> entries) {
        List<String> lines = new ArrayList<>(entries.size());
        for (NotificationEntry entry : entries) {
            lines.add(formatBatchDiscordLine(entry));
        }

        List<String> chunks = chunkLines(lines, MAX_EMBED_DESCRIPTION);
        List<Map<String, Object>> embeds = new ArrayList<>(chunks.size());
        String appName = resolveAppName();
        String timestamp = Instant.now().toString();
        String baseUrl = resolveBaseUrl();

        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> embed = new LinkedHashMap<>();
            String title = chunks.size() == 1 ? header : header + " (" + (i + 1) + "/" + chunks.size() + ")";
            embed.put("title", truncate(title, MAX_EMBED_TITLE));
            if (i == 0 && baseUrl != null) {
                embed.put("url", baseUrl + "/admin/activity");
            }
            embed.put("color", COLOR_INFO);
            embed.put("description", chunks.get(i));
            embed.put("footer", Map.of("text", appName + " • " + entries.size() + (entries.size() == 1 ? " event" : " events")));
            embed.put("timestamp", timestamp);
            embeds.add(embed);
        }
        return embeds;
    }

    private String formatBatchDiscordLine(NotificationEntry entry) {
        String action = batchActionLabel(entry.type());
        String itemText = entry.primaryUrl() != null
                ? "[" + escapeDiscordLinkLabel(entry.itemName()) + "](" + entry.primaryUrl() + ")"
                : escapeDiscord(entry.itemName()) + (entry.uuid().isBlank() ? "" : " (`" + entry.uuid() + "`)");
        StringBuilder line = new StringBuilder("• **").append(action).append("** — ").append(itemText);
        if (entry.type() == EventType.UPLOAD || entry.type() == EventType.PASTE_CREATE || entry.type() == EventType.PASTE_EDIT) {
            line.append(" (").append(FileUtils.formatFileSize(entry.size())).append(')');
        }
        return line.toString();
    }

    private static List<String> chunkLines(List<String> lines, int maxChunkLength) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String rawLine : lines) {
            String line = truncate(rawLine, maxChunkLength);
            if (!current.isEmpty() && current.length() + 1 + line.length() > maxChunkLength) {
                chunks.add(current.toString());
                current = new StringBuilder();
            }
            if (!current.isEmpty()) {
                current.append('\n');
            }
            current.append(line);
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    /**
     * Constructs a {@link JavaMailSenderImpl} from the current application settings.
     * Returns {@code null} if no SMTP host is configured.
     */
    private JavaMailSenderImpl resolveMailSender() {
        String host = safeString(applicationSettingsService.getSmtpHost());
        Integer port = applicationSettingsService.getSmtpPort();
        String username = safeString(applicationSettingsService.getSmtpUsername());
        String password = safeString(applicationSettingsService.getSmtpPassword());
        boolean useTls = applicationSettingsService.isSmtpUseTls();
        boolean useSsl = applicationSettingsService.isSmtpUseSsl();

        if (host.isBlank()) {
            return null;
        }

        JavaMailSenderImpl mailSender = new JavaMailSenderImpl();
        mailSender.setHost(host);
        mailSender.setPort(Objects.requireNonNullElse(port, 587));
        mailSender.setUsername(username);
        mailSender.setPassword(password);

        var props = mailSender.getJavaMailProperties();
        boolean hasAuth = !username.isBlank();
        props.put("mail.smtp.auth", String.valueOf(hasAuth));
        props.put("mail.smtp.starttls.enable", String.valueOf(!useSsl && useTls));
        // Without this, a server that does not offer STARTTLS gets the credentials in clear text.
        props.put("mail.smtp.starttls.required", String.valueOf(!useSsl && useTls));
        props.put("mail.smtp.ssl.enable", String.valueOf(useSsl));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        // Applies to both a direct SSL connection and a STARTTLS upgrade -- without it JavaMail
        // negotiates TLS but never checks the cert's hostname against the configured SMTP host.
        if (useSsl || useTls) {
            props.put("mail.smtp.ssl.checkserveridentity", "true");
        }
        if (useSsl) {
            props.put("mail.smtp.socketFactory.port", String.valueOf(Objects.requireNonNullElse(port, 465)));
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
        }

        return mailSender;
    }

    /**
     * Parses the comma-separated email recipient list from settings into an array.
     *
     * @return non-blank recipient addresses, or an empty array if none are configured
     */
    private String[] parseRecipients() {
        return Optional.ofNullable(applicationSettingsService.getEmailTo())
                .map(value -> Arrays.stream(value.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toArray(String[]::new))
                .orElseGet(() -> new String[0]);
    }

    /**
     * Returns {@code true} if Discord notifications are enabled and a webhook URL is set.
     */
    private boolean shouldSendDiscord() {
        String discordUrl = safeString(applicationSettingsService.getDiscordWebhookUrl());
        return applicationSettingsService.isDiscordWebhookEnabled() && !discordUrl.isBlank();
    }

    /**
     * Returns {@code true} if email notifications are enabled and recipients are configured.
     */
    private boolean shouldSendEmail() {
        return applicationSettingsService.isEmailNotificationsEnabled() && hasEmailRecipients();
    }

    /**
     * Returns {@code true} if batch mode is enabled and at least one channel is active.
     */
    private boolean shouldUseBatching(boolean sendDiscord, boolean sendEmail) {
        return applicationSettingsService.isNotificationBatchEnabled() && (sendDiscord || sendEmail);
    }

    /**
     * Starts the batch-flush scheduler if it is not already running.
     * The scheduler polls every {@value #DEFAULT_FLUSH_POLL_SECONDS} seconds.
     *
     * @param sendDiscord whether Discord is currently active (used to decide if scheduler is needed)
     * @param sendEmail   whether email is currently active
     */
    private void startSchedulerIfNeeded(boolean sendDiscord, boolean sendEmail) {
        if (!shouldUseBatching(sendDiscord, sendEmail)) {
            stopSchedulerIfIdle();
            return;
        }

        synchronized (schedulerLock) {
            if (scheduler != null && !scheduler.isShutdown()) {
                return;
            }

            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r);
                t.setDaemon(true);
                t.setName("notification-batch-flush");
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::flushBatchIfDue, DEFAULT_FLUSH_POLL_SECONDS, DEFAULT_FLUSH_POLL_SECONDS, TimeUnit.SECONDS);
        }
    }

    /**
     * Shuts down the batch-flush scheduler immediately if one is running.
     * Safe to call when batching is disabled or no notifications are pending.
     */
    private void stopSchedulerIfIdle() {
        synchronized (schedulerLock) {
            if (scheduler == null) {
                return;
            }

            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private record NotificationEntry(EventType type,
                                     String emailEvent,
                                     String itemName,
                                     String uuid,
                                     long size,
                                     String primaryUrl,
                                     String emailSummary,
                                     String emailDetails) {
    }

    /**
     * Result of a notification test (Discord or email).
     *
     * @param success {@code true} if the test message was delivered
     * @param message localised description of the outcome
     */
    public record NotificationTestResult(boolean success, String message) {
        public static NotificationTestResult success(String message) {
            return new NotificationTestResult(true, message);
        }

        public static NotificationTestResult failure(String message) {
            return new NotificationTestResult(false, message);
        }
    }
}
