package org.rostislav.quickdrop.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.rostislav.quickdrop.config.AppPasswordLogin;
import org.rostislav.quickdrop.entity.*;
import org.rostislav.quickdrop.model.*;
import org.rostislav.quickdrop.service.*;
import org.rostislav.quickdrop.util.ActivityLogCsv;
import org.rostislav.quickdrop.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.rostislav.quickdrop.util.FileUtils.*;

/**
 * Handles all admin UI pages and admin-only actions under {@code /admin}.
 *
 * <p>Access to every endpoint in this controller is guarded by
 * {@link org.rostislav.quickdrop.interceptor.AdminPasswordInterceptor}, which
 * redirects unauthenticated requests to the admin login page.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Dashboard analytics display</li>
 *   <li>Paginated file and paste management (list, delete, hide, keep-indefinitely)</li>
 *   <li>Paste history views</li>
 *   <li>Application settings read and write (form and JSON API variants)</li>
 *   <li>Admin password setup and login/logout</li>
 *   <li>On-demand notification tests (Discord / email)</li>
 * </ul>
 */
@Controller
@RequestMapping("/admin")
public class AdminViewController {

    /** How far ahead the dashboard warns about files due for auto-deletion. */
    private static final int EXPIRING_SOON_WINDOW_DAYS = 7;

    /** Rows fetched per round trip when streaming a CSV export. */
    private static final int EXPORT_PAGE_SIZE = 1000;

    /** Number of activity-log entries shown in the dashboard feed. */
    private static final int RECENT_ACTIVITY_LIMIT = 6;
    private static final MediaType PLAIN_TEXT_UTF8 = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
    private static final String ANALYTICS_ATTR = "analytics";
    private static final String PAGE_SIZE_ATTR = "pageSize";
    private static final String QUERY_PARAM = "query";
    private static final String REDIRECT_ADMIN_DASHBOARD = "redirect:/admin/dashboard";
    private static final String REDIRECT_ADMIN_PREFIX = "redirect:/admin/";
    private static final Logger logger = LoggerFactory.getLogger(AdminViewController.class);
    private final ApplicationSettingsService applicationSettingsService;
    private final AnalyticsService analyticsService;
    private final FileQueryService fileQueryService;
    private final FileLifecycleService fileLifecycleService;
    private final PasteService pasteService;
    private final SessionService sessionService;
    private final SystemInfoService systemInfoService;
    private final NotificationService notificationService;
    private final ShortLinkService shortLinkService;
    private final MessageSource messageSource;

    public AdminViewController(ApplicationSettingsService applicationSettingsService,
                               AnalyticsService analyticsService,
                               FileQueryService fileQueryService,
                               FileLifecycleService fileLifecycleService,
                               PasteService pasteService,
                               SessionService sessionService,
                               SystemInfoService systemInfoService,
                               NotificationService notificationService,
                               ShortLinkService shortLinkService,
                               MessageSource messageSource) {
        this.applicationSettingsService = applicationSettingsService;
        this.analyticsService = analyticsService;
        this.fileQueryService = fileQueryService;
        this.fileLifecycleService = fileLifecycleService;
        this.pasteService = pasteService;
        this.sessionService = sessionService;
        this.systemInfoService = systemInfoService;
        this.notificationService = notificationService;
        this.shortLinkService = shortLinkService;
        this.messageSource = messageSource;
    }

    @GetMapping("/dashboard")
    public String getDashboardPage(Model model) {
        AnalyticsDataView analytics = analyticsService.getAnalytics();
        model.addAttribute(ANALYTICS_ATTR, analytics);
        // Signal, not just counters: what is about to happen, and what just happened.
        model.addAttribute("expiringSoonCount", fileQueryService.countFilesExpiringWithin(
                applicationSettingsService.getMaxFileLifeTime(), EXPIRING_SOON_WINDOW_DAYS));
        model.addAttribute("expiringSoonDays", EXPIRING_SOON_WINDOW_DAYS);
        model.addAttribute("recentActivity", analyticsService.getRecentActivity(RECENT_ACTIVITY_LIMIT));
        model.addAttribute("isAdminDashboardPage", true);
        return "dashboard";
    }

    @GetMapping("/files")
    public String getFilesPage(@RequestParam(name = "page", defaultValue = "0") int page,
                               @RequestParam(name = "size", defaultValue = "20") int size,
                               @RequestParam(name = QUERY_PARAM, required = false) String query,
                               @RequestParam(name = "deleted", defaultValue = "false") boolean showDeleted,
                               Model model) {
        int pageNumber = clampPage(page);
        int pageSize = clampSize(size);

        Page<FileEntityView> filesPage = showDeleted
                ? fileQueryService.getDeletedFilesWithDownloadCounts(PageRequest.of(pageNumber, pageSize), query)
                : fileQueryService.getFilesWithDownloadCounts(PageRequest.of(pageNumber, pageSize), query);
        model.addAttribute("filesPage", filesPage);
        model.addAttribute(PAGE_SIZE_ATTR, pageSize);
        model.addAttribute(QUERY_PARAM, query == null ? "" : query);
        model.addAttribute("showDeleted", showDeleted);

        AnalyticsDataView analytics = analyticsService.getAnalytics();
        model.addAttribute(ANALYTICS_ATTR, analytics);

        return "admin-files";
    }

    @GetMapping("/pastes")
    public String getPastesPage(@RequestParam(name = "page", defaultValue = "0") int page,
                                @RequestParam(name = "size", defaultValue = "20") int size,
                                @RequestParam(name = QUERY_PARAM, required = false) String query,
                                @RequestParam(name = "deleted", defaultValue = "false") boolean showDeleted,
                                Model model) {
        int pageNumber = clampPage(page);
        int pageSize = clampSize(size);

        Page<PasteEntityView> pastesPage = showDeleted
                ? pasteService.getDeletedPaginatedPastes(PageRequest.of(pageNumber, pageSize), query)
                : pasteService.getPaginatedPastes(PageRequest.of(pageNumber, pageSize), query);
        model.addAttribute("pastesPage", pastesPage);
        model.addAttribute(PAGE_SIZE_ATTR, pageSize);
        model.addAttribute(QUERY_PARAM, query == null ? "" : query);
        model.addAttribute("showDeleted", showDeleted);

        AnalyticsDataView analytics = analyticsService.getAnalytics();
        model.addAttribute(ANALYTICS_ATTR, analytics);

        return "admin-pastes";
    }

    @GetMapping("/pastes/{uuid}/history")
    public String getPasteHistoryPage(@PathVariable String uuid, Model model) {
        Upload fileEntity = fileQueryService.getFile(uuid).orElse(null);
        if (!(fileEntity instanceof Paste)) {
            return "redirect:/admin/pastes";
        }
        long totalViews = analyticsService.getTotalViewsByPaste(uuid);
        PasteEntityView pasteView = new PasteEntityView(fileEntity, totalViews);

        List<ActivityLogEntry> actionLogs = analyticsService.getHistoryByFile(uuid)
                .stream()
                .map(ActivityLogEntry::new)
                .toList();

        model.addAttribute("paste", pasteView);
        model.addAttribute("actionLogs", actionLogs);
        return "admin-paste-history";
    }

    @GetMapping("/setup")
    public String showSetupPage() {
        if (applicationSettingsService.isAdminPasswordSet()) {
            return "redirect:dashboard";
        }
        return "welcome";
    }

    @PostMapping("/setup")
    public String setAdminPassword(String adminPassword) {
        // Unauthenticated endpoint -- refuse to overwrite an existing password.
        if (applicationSettingsService.isAdminPasswordSet()) {
            return REDIRECT_ADMIN_DASHBOARD;
        }
        if (adminPassword == null || adminPassword.isBlank()) {
            return "redirect:setup";
        }
        applicationSettingsService.setAdminPassword(adminPassword);
        return "redirect:dashboard";
    }

    @GetMapping("/settings")
    public String getSettingsPage(@RequestParam(value = "error", required = false) String error, Model model) {
        ApplicationSettingsEntity settings = applicationSettingsService.getApplicationSettings();

        ApplicationSettingsViewModel applicationSettingsViewModel = new ApplicationSettingsViewModel(settings);
        applicationSettingsViewModel.setMaxFileSize(bytesToMegabytes(settings.getMaxFileSize()));

        model.addAttribute("settings", applicationSettingsViewModel);
        model.addAttribute("aboutInfo", systemInfoService.getAboutInfo());

        try {
            var cron = CronExpression.parse(settings.getFileDeletionCron());
            var next = cron.next(java.time.LocalDateTime.now());
            String nextText = next != null ? next.toString() : "No upcoming run";
            model.addAttribute("cronNextRunText", nextText);
        } catch (IllegalArgumentException e) {
            model.addAttribute("cronNextRunText", "Invalid cron expression");
        }

        if (error != null) {
            model.addAttribute("error", error);
        }
        return "settings";
    }

    @PostMapping("/save")
    public String saveSettings(ApplicationSettingsViewModel settings,
                               @RequestParam(value = "appLogo", required = false) MultipartFile appLogo,
                               @RequestParam(value = "clearLogo", required = false, defaultValue = "false") boolean clearLogo,
                               @RequestParam(value = "adminPassword", required = false) String adminPassword,
                               HttpServletRequest request,
                               HttpServletResponse response) {
        String validationError = applySettingsPreprocessing(settings, request);
        if (validationError != null) {
            return "redirect:settings?error=" + validationError;
        }
        try {
            applicationSettingsService.updateApplicationSettings(settings, settings.getAppPassword(), appLogo, clearLogo);
        } catch (InvalidLogoException e) {
            logger.warn("Logo upload rejected: {}", e.getMessage());
            return "redirect:settings?error=invalidLogo";
        }
        if (adminPassword != null && !adminPassword.isBlank()) {
            applicationSettingsService.setAdminPassword(adminPassword);
        }
        endOtherLoginsOnPasswordChange(settings.getAppPassword(), adminPassword, request, response);
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        analyticsService.logEvent(EventType.ADMIN_SETTINGS_CHANGE, info.ipAddress(), info.userAgent());
        return "redirect:settings";
    }

    @PostMapping("/api/save")
    @ResponseBody
    public ResponseEntity<String> saveSettingsApi(ApplicationSettingsViewModel settings,
                                                  @RequestParam(value = "appLogo", required = false) MultipartFile appLogo,
                                                  @RequestParam(value = "clearLogo", required = false, defaultValue = "false") boolean clearLogo,
                                                  @RequestParam(value = "adminPassword", required = false) String adminPassword,
                                                  HttpServletRequest request,
                                                  Locale locale,
                                                  HttpServletResponse response) {
        String validationError = applySettingsPreprocessing(settings, request);
        if (validationError != null) {
            return ResponseEntity.badRequest().contentType(PLAIN_TEXT_UTF8)
                    .body(validationErrorMessage(validationError, locale));
        }
        try {
            applicationSettingsService.updateApplicationSettings(settings, settings.getAppPassword(), appLogo, clearLogo);
        } catch (InvalidLogoException e) {
            logger.warn("Logo upload rejected: {}", e.getMessage());
            return ResponseEntity.badRequest().contentType(PLAIN_TEXT_UTF8)
                    .body(validationErrorMessage("invalidLogo", locale));
        }
        if (adminPassword != null && !adminPassword.isBlank()) {
            applicationSettingsService.setAdminPassword(adminPassword);
        }
        endOtherLoginsOnPasswordChange(settings.getAppPassword(), adminPassword, request, response);
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        analyticsService.logEvent(EventType.ADMIN_SETTINGS_CHANGE, info.ipAddress(), info.userAgent());
        return ResponseEntity.ok("Settings saved");
    }

    /** Other logins end when either password changes; the caller making the change stays signed in. */
    private void endOtherLoginsOnPasswordChange(String appPassword, String adminPassword,
                                                HttpServletRequest request, HttpServletResponse response) {
        boolean appPasswordChanged = appPassword != null && !appPassword.isEmpty();
        boolean adminPasswordChanged = adminPassword != null && !adminPassword.isBlank();
        if (appPasswordChanged) {
            AppPasswordLogin.renew(applicationSettingsService.getAppPasswordHash(), request, response);
        }
        if (appPasswordChanged || adminPasswordChanged) {
            sessionService.revokeOtherAdminTokens(request);
        }
    }

    /**
     * Accepts a reputation provider's licence terms and enables it in one step — the only
     * path that can turn a provider on (see {@link ApplicationSettingsService#acceptReputationProviderTerms}).
     * Called by the licence-acceptance modal on the settings page, not by the general
     * settings-save form.
     *
     * @param provider one of {@code "phishing_army"}, {@code "urlhaus"}, {@code "safe_browsing"}, {@code "netapi"}
     * @return 200 on success, 400 if {@code provider} isn't recognised
     */
    @PostMapping("/settings/accept-reputation-terms")
    @ResponseBody
    public ResponseEntity<String> acceptReputationTerms(@RequestParam String provider, HttpServletRequest request) {
        boolean accepted = applicationSettingsService.acceptReputationProviderTerms(provider);
        if (!accepted) {
            return ResponseEntity.badRequest().body("Unknown provider");
        }
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        analyticsService.logEvent(EventType.ADMIN_SETTINGS_CHANGE, info.ipAddress(), info.userAgent());
        return ResponseEntity.ok("Accepted");
    }

    /**
     * Validates and normalises the submitted settings before they're persisted. Returns
     * {@code null} when valid, or an error code consumed by both callers above
     * ({@code saveSettings} redirects with {@code ?error=<code>}, {@code saveSettingsApi}
     * maps it to a message via {@link #validationErrorMessage}).
     */
    private String applySettingsPreprocessing(ApplicationSettingsViewModel settings, HttpServletRequest request) {
        settings.setMaxFileSize(megabytesToBytes(settings.getMaxFileSize()));
        if (request.getParameter("maxPreviewSizeBytes") != null) {
            try {
                long previewMb = Long.parseLong(request.getParameter("maxPreviewSizeBytes"));
                settings.setMaxPreviewSizeBytes(previewMb * 1024 * 1024);
            } catch (NumberFormatException ignored) {
            }
        }

        if (settings.getMaxFileSize() <= 0) {
            return "invalidMaxFileSize";
        }
        if (settings.getMaxFileLifeTime() < 1) {
            return "invalidRetention";
        }
        String storagePath = settings.getFileStoragePath();
        if (storagePath == null || storagePath.isBlank() || !isSafeStoragePath(storagePath)) {
            return "invalidStoragePath";
        }
        // Optional field; API callers may omit it -- coerce blank to the default rather than
        // persisting null, which the startup lookup can't read.
        String logPath = settings.getLogStoragePath();
        if (logPath == null || logPath.isBlank()) {
            settings.setLogStoragePath(ApplicationSettingsService.DEFAULT_LOG_STORAGE_PATH);
        } else if (!isSafeStoragePath(logPath)) {
            return "invalidLogStoragePath";
        }

        if (!CronExpression.isValidExpression(settings.getFileDeletionCron())
                || !isBlankOrValidCron(settings.getReputationFeedCron())
                || !isBlankOrValidCron(settings.getActivityRetentionCron())) {
            return "invalidCron";
        }
        // Separate code: this one is edited on the Backups page, not on the settings page.
        if (!isBlankOrValidCron(settings.getBackupCron())) {
            return "invalidBackupCron";
        }
        String rawPublicBaseUrl = settings.getPublicBaseUrl();
        if (rawPublicBaseUrl != null && !rawPublicBaseUrl.isBlank()
                && ApplicationSettingsService.normalizePublicBaseUrl(rawPublicBaseUrl) == null) {
            return "invalidPublicBaseUrl";
        }

        return null;
    }

    private static boolean isBlankOrValidCron(String cron) {
        return cron == null || cron.isBlank() || CronExpression.isValidExpression(cron);
    }

    // Absolute paths are deliberately allowed (Docker deployments mount /app/files, and
    // dev/test tooling points this at temp directories) — only outward directory-traversal
    // and a short list of well-known OS-critical directories are rejected.
    private static final java.util.List<String> DANGEROUS_STORAGE_ROOTS = java.util.List.of(
            "c:/windows", "c:/program files", "c:/program files (x86)",
            "/etc", "/bin", "/sbin", "/usr", "/sys", "/proc", "/boot", "/dev", "/root", "/var"
    );

    /** Rejects traversal-escaping paths and OS-critical directories; absolute paths are otherwise allowed (see {@link #DANGEROUS_STORAGE_ROOTS}). */
    private boolean isSafeStoragePath(String storagePath) {
        try {
            java.nio.file.Path path = java.nio.file.Path.of(storagePath);
            String normalized = path.normalize().toString().replace('\\', '/');
            if (normalized.equals("..") || normalized.startsWith("../")) {
                return false;
            }
            String lower = normalized.toLowerCase(java.util.Locale.ROOT);
            if (lower.equals("/") || lower.matches("^[a-z]:/?$")) {
                return false; // filesystem/drive root itself
            }
            for (String dangerous : DANGEROUS_STORAGE_ROOTS) {
                if (lower.equals(dangerous) || lower.startsWith(dangerous + "/")) {
                    return false;
                }
            }
            return true;
        } catch (java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    private String validationErrorMessage(String code, Locale locale) {
        return switch (code) {
            case "invalidMaxFileSize" -> "Max file size must be greater than zero";
            case "invalidRetention" -> "File retention must be at least 1 day";
            case "invalidStoragePath" -> "Storage path must be a relative path under the app directory";
            case "invalidLogStoragePath" -> "Log storage path must be a relative path under the app directory";
            case "invalidCron" -> "Invalid cron expression";
            case "invalidBackupCron" -> messageSource.getMessage("validation.settings.backupCron", null, locale);
            case "invalidLogo" -> messageSource.getMessage("validation.settings.logo", null, locale);
            case "invalidPublicBaseUrl" -> "Public base URL must start with http:// or https:// and include a valid host";
            default -> "Invalid settings";
        };
    }

    @PostMapping("/password")
    public String checkAdminPassword(@RequestParam String password, HttpServletRequest request) {
        String adminPasswordHash = applicationSettingsService.getAdminPasswordHash();
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());

        if (adminPasswordHash == null || adminPasswordHash.isBlank()) {
            return "redirect:/admin/setup";
        }

        if (BCrypt.checkpw(password, adminPasswordHash)) {
            String adminAccessToken = sessionService.addAdminToken(UUID.randomUUID().toString());
            SessionService.rotateSessionId(request);
            HttpSession session = request.getSession();
            session.setAttribute(SessionService.ADMIN_SESSION_TOKEN_ATTR, adminAccessToken);
            session.setAttribute("admin-ip", info.ipAddress());
            session.setAttribute("admin-ua", info.userAgent());
            analyticsService.logEvent(EventType.ADMIN_LOGIN, info.ipAddress(), info.userAgent());
            return "redirect:dashboard";
        } else {
            analyticsService.logEvent(EventType.ADMIN_LOGIN_FAIL, info.ipAddress(), info.userAgent());
            return "redirect:password?error";
        }
    }

    @GetMapping({"", "/"})
    public String getAdminRoot() {
        return REDIRECT_ADMIN_DASHBOARD;
    }

    @PostMapping("/logout")
    public String logout(HttpServletRequest request) {
        if (sessionService.hasValidAdminSession(request)) {
            RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
            analyticsService.logEvent(EventType.ADMIN_LOGOUT, info.ipAddress(), info.userAgent());
        }
        sessionService.invalidateAdminSession(request);
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return "redirect:/";
    }

    @GetMapping("/password")
    public String showAdminPasswordPage() {
        return "admin-password";
    }

    @PostMapping("/keep-indefinitely/{uuid}")
    public String updateKeepIndefinitely(@PathVariable String uuid,
                                         @RequestParam(required = false, defaultValue = "false") boolean keepIndefinitely,
                                         @RequestParam(defaultValue = "files") String source,
                                         HttpServletRequest request) {
        fileLifecycleService.updateKeepIndefinitely(uuid, keepIndefinitely, request);
        return REDIRECT_ADMIN_PREFIX + safeAdminSource(source);
    }

    @PostMapping("/toggle-hidden/{uuid}")
    public String toggleHidden(@PathVariable String uuid,
                               @RequestParam(defaultValue = "files") String source,
                               HttpServletRequest request) {
        fileLifecycleService.toggleHidden(uuid, request);
        return REDIRECT_ADMIN_PREFIX + safeAdminSource(source);
    }

    private static boolean isAjaxRequest(HttpServletRequest request) {
        return "XMLHttpRequest".equalsIgnoreCase(request.getHeader("X-Requested-With"));
    }

    @PostMapping("/delete/{uuid}")
    public Object deleteFile(@PathVariable String uuid,
                             @RequestParam(defaultValue = "files") String source,
                             HttpServletRequest request) {
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        boolean deleted = fileLifecycleService.deleteFileFromDatabaseAndFileSystem(uuid, info.ipAddress(), info.userAgent());
        if (isAjaxRequest(request)) {
            return deleted
                    ? ResponseEntity.noContent().build()
                    : ResponseEntity.internalServerError().build();
        }
        return REDIRECT_ADMIN_PREFIX + safeAdminSource(source);
    }

    /** Whitelists {@code source} to known admin sub-pages to prevent open redirects; anything else falls back to {@code "files"}. */
    private static String safeAdminSource(String source) {
        return java.util.Set.of("files", "pastes", "links").contains(source) ? source : "files";
    }

    /**
     * Legacy URL: existing bookmarks/links to the pre-merge share-links page land on the
     * merged {@code /admin/links} page instead (defaulting to the upload-share-links tab).
     */
    @GetMapping("/share-links")
    public String redirectLegacyShareLinksPage() {
        return "redirect:/admin/links";
    }

    /**
     * Displays the merged short-links admin page — upload-share links and general-purpose
     * redirect links, switchable via {@code kind} — with search, filters, sort, and pagination.
     *
     * @param kind   {@code "share"} (default) or {@code "redirect"}
     * @param type   share-links only: {@code "file"}, {@code "paste"}, or omitted for all
     * @param sortBy {@code "created"} (default), {@code "name"} (share only), {@code "expiry"}, or {@code "downloads"}
     */
    @GetMapping("/links")
    public String getLinksPage(@RequestParam(defaultValue = "share") String kind,
                               @RequestParam(name = "page", defaultValue = "0") int page,
                               @RequestParam(name = "size", defaultValue = "20") int size,
                               @RequestParam(required = false) String query,
                               @RequestParam(required = false) String type,
                               @RequestParam(defaultValue = "false") boolean noExpiry,
                               @RequestParam(defaultValue = "false") boolean unlimited,
                               @RequestParam(defaultValue = "created") String sortBy,
                               @RequestParam(defaultValue = "desc") String sortDir,
                               Model model) {
        int pageNumber = clampPage(page);
        int pageSize = clampSize(size);
        String trimmedQuery = (query == null || query.isBlank()) ? null : query;
        boolean isRedirect = "redirect".equals(kind);

        model.addAttribute("kind", isRedirect ? "redirect" : "share");
        // Both counts, so the kind tabs can say how many of each exist before you switch.
        long[] linkCounts = fileQueryService.countActiveLinksByKind();
        model.addAttribute("shareLinkCount", linkCounts[0]);
        model.addAttribute("redirectLinkCount", linkCounts[1]);
        model.addAttribute(PAGE_SIZE_ATTR, pageSize);
        model.addAttribute(QUERY_PARAM, query == null ? "" : query);
        model.addAttribute("type", type == null ? "" : type);
        model.addAttribute("noExpiry", noExpiry);
        model.addAttribute("unlimited", unlimited);
        model.addAttribute("sortBy", sortBy);
        model.addAttribute("sortDir", sortDir);

        if (isRedirect) {
            Sort sort = buildRedirectLinkSort(sortBy, sortDir);
            Page<RedirectLink> redirectLinksPage = fileQueryService.getFilteredRedirectLinks(
                    LocalDate.now(), noExpiry, unlimited, trimmedQuery, PageRequest.of(pageNumber, pageSize, sort));
            model.addAttribute("redirectLinksPage", redirectLinksPage);
            model.addAttribute("totalActive", redirectLinksPage.getTotalElements());
        } else {
            Boolean isPaste = switch (type != null ? type : "") {
                case "file" -> false;
                case "paste" -> true;
                default -> null;
            };
            Sort sort = buildShareSort(sortBy, sortDir);
            Page<UploadShareLink> tokensPage = fileQueryService.getFilteredShareTokens(
                    LocalDate.now(), isPaste, noExpiry, unlimited, trimmedQuery, PageRequest.of(pageNumber, pageSize, sort));
            model.addAttribute("tokensPage", tokensPage);
            model.addAttribute("totalActive", tokensPage.getTotalElements());
        }

        return "admin-links";
    }

    /** Sort for the share-links tab. sortBy: created (default), name, expiry, or downloads. */
    private Sort buildShareSort(String sortBy, String sortDir) {
        Sort.Direction dir = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        return switch (sortBy) {
            case "name" -> Sort.by(dir, "upload.name");
            case "expiry" -> Sort.by(dir, "expirationDate");
            case "downloads" -> Sort.by(dir, "remainingUses");
            default -> Sort.by(dir, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"));
        };
    }

    /** Sort for the redirect-links tab; no "name" option since redirect links have no upload to sort by name. sortBy: created (default), expiry, or downloads. */
    private Sort buildRedirectLinkSort(String sortBy, String sortDir) {
        Sort.Direction dir = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        return switch (sortBy) {
            case "expiry" -> Sort.by(dir, "expirationDate");
            case "downloads" -> Sort.by(dir, "remainingUses");
            default -> Sort.by(dir, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"));
        };
    }

    /** Revokes an upload-share token and redirects back to the merged links page. */
    @PostMapping("/links/revoke-share/{id}")
    public String revokeShareToken(@PathVariable Long id, HttpServletRequest request) {
        fileLifecycleService.revokeShareToken(id, request);
        return "redirect:/admin/links";
    }

    /** Revokes a redirect link and redirects back to the redirect-links tab. */
    @PostMapping("/links/revoke-redirect/{id}")
    public String revokeRedirectLink(@PathVariable Long id, HttpServletRequest request) {
        RequesterInfo info = FileUtils.getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        shortLinkService.revokeRedirectLink(id, info.ipAddress());
        return "redirect:/admin/links?kind=redirect";
    }

    /**
     * Displays the activity log with optional date-range, event-type, source, IP, and
     * user-agent filters.
     *
     * @param eventType  an {@link EventType} name, or an {@link EventCategory} name to
     *                   include every type in that category
     * @param sourceType {@code "file"}, {@code "paste"}, {@code "system"}, or blank for all
     */
    @GetMapping("/activity")
    public String getActivityPage(@RequestParam(required = false) String startDate,
                                  @RequestParam(required = false) String endDate,
                                  @RequestParam(required = false) String eventType,
                                  @RequestParam(required = false) String ip,
                                  @RequestParam(required = false) String ua,
                                  @RequestParam(required = false) String sourceType,
                                  @RequestParam(name = "page", defaultValue = "0") int page,
                                  @RequestParam(name = "size", defaultValue = "30") int size,
                                  Model model) {
        int pageNumber = clampPage(page);
        int pageSize = clampSize(size);

        LocalDateTime start = parseFilterDate(startDate);
        LocalDateTime end = parseFilterDate(endDate);
        List<EventType> typeFilter = parseFilterEventType(eventType);

        // Normalise blank strings to null so service-layer filters treat them as "no filter".
        String ipFilter = (ip == null || ip.isBlank()) ? null : ip;
        String uaFilter = (ua == null || ua.isBlank()) ? null : ua;
        // Normalisation (lowercase, blank→null) is owned by AnalyticsService; pass raw value.
        Page<ActivityLog> activityPage = analyticsService.getFilteredActivity(
                start, end, typeFilter, ipFilter, uaFilter, sourceType, PageRequest.of(pageNumber, pageSize));

        // Resolve the display value after the service has normalised it.
        String resolvedSourceType = (sourceType == null || sourceType.isBlank()) ? "" : sourceType.toLowerCase();
        model.addAttribute("activityPage", activityPage);
        model.addAttribute(PAGE_SIZE_ATTR, pageSize);
        model.addAttribute("eventTypes", Arrays.asList(EventType.values()));
        model.addAttribute("eventTypesByCategory", eventTypesByCategory());
        model.addAttribute("selectedEventType", eventType == null ? "" : eventType);
        model.addAttribute("startDate", startDate == null ? "" : startDate);
        model.addAttribute("endDate", endDate == null ? "" : endDate);
        model.addAttribute("ip", ip == null ? "" : ip);
        model.addAttribute("ua", ua == null ? "" : ua);
        model.addAttribute("sourceType", resolvedSourceType);
        return "admin-activity";
    }

    /** Streams the activity log as CSV, paged internally so an unfiltered export doesn't pull the whole table into heap. */
    @GetMapping("/activity/export")
    public ResponseEntity<StreamingResponseBody> exportActivity(@RequestParam(required = false) String startDate,
                                                                @RequestParam(required = false) String endDate,
                                                                @RequestParam(required = false) String eventType,
                                                                @RequestParam(required = false) String ip,
                                                                @RequestParam(required = false) String ua,
                                                                @RequestParam(required = false) String sourceType) {
        LocalDateTime start = parseFilterDate(startDate);
        LocalDateTime end = parseFilterDate(endDate);
        List<EventType> typeFilter = parseFilterEventType(eventType);
        String ipFilter = (ip == null || ip.isBlank()) ? null : ip;
        String uaFilter = (ua == null || ua.isBlank()) ? null : ua;

        String filename = "quickdrop-activity-"
                + LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss"))
                + ".csv";

        StreamingResponseBody body = outputStream -> {
            try (java.io.Writer writer = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(outputStream, java.nio.charset.StandardCharsets.UTF_8))) {
                ActivityLogCsv.writeHeader(writer);
                int page = 0;
                Page<ActivityLog> slice;
                do {
                    slice = analyticsService.getFilteredActivity(start, end, typeFilter, ipFilter, uaFilter,
                            sourceType, PageRequest.of(page, EXPORT_PAGE_SIZE));
                    for (ActivityLog entry : slice.getContent()) {
                        ActivityLogCsv.writeRow(writer, entry);
                    }
                    page++;
                } while (slice.hasNext());
            }
        };

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .body(body);
    }

    /** Returns the parsed timestamp, or {@code null} when absent or unparseable. */
    private static LocalDateTime parseFilterDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Resolves the value as an {@link EventType} name, or an {@link EventCategory} name
     * (expanding to every type in it) if that fails. The two enums share no constant names,
     * so there's no ambiguity. Returns {@code null} if neither matches.
     */
    private static List<EventType> parseFilterEventType(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalised = value.toUpperCase();
        try {
            return List.of(EventType.valueOf(normalised));
        } catch (IllegalArgumentException ignored) {
            // fall through to the category interpretation
        }
        try {
            EventCategory category = EventCategory.valueOf(normalised);
            return Arrays.stream(EventType.values())
                    .filter(type -> type.getCategory() == category)
                    .toList();
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Groups the event types by category, preserving declaration order, for the filter dropdown. */
    private static Map<EventCategory, List<EventType>> eventTypesByCategory() {
        Map<EventCategory, List<EventType>> grouped = new LinkedHashMap<>();
        for (EventCategory category : EventCategory.values()) {
            grouped.put(category, Arrays.stream(EventType.values())
                    .filter(type -> type.getCategory() == category)
                    .toList());
        }
        return grouped;
    }

    @PostMapping("/notification-test")
    @ResponseBody
    public ResponseEntity<String> sendNotificationTest(@RequestParam String target) {
        return switch (target.toLowerCase()) {
            case "discord" -> {
                var result = notificationService.sendTestDiscord();
                if (result.success()) {
                    yield ResponseEntity.ok(result.message());
                }
                logger.warn("Discord test notification failed: {}", result.message());
                yield ResponseEntity.badRequest().body(result.message());
            }
            case "email" -> {
                var result = notificationService.sendTestEmail();
                if (result.success()) {
                    yield ResponseEntity.ok(result.message());
                }
                logger.warn("Email test notification failed: {}", result.message());
                yield ResponseEntity.badRequest().body(result.message());
            }
            default -> ResponseEntity.badRequest().body("Unknown notification target.");
        };
    }
}
