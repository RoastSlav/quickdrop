package org.rostislav.quickdrop.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.ShortLink;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.repository.ShortLinkRepository;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.rostislav.quickdrop.service.LinkGuard;
import org.rostislav.quickdrop.service.SessionService;
import org.rostislav.quickdrop.service.ShortCodeService;
import org.rostislav.quickdrop.service.ShortLinkService;
import org.rostislav.quickdrop.service.UrlNormalizationService;
import org.rostislav.quickdrop.model.RequesterInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

import java.net.URI;
import java.util.Optional;

import static org.rostislav.quickdrop.util.FileUtils.getRequesterInfo;
import static org.rostislav.quickdrop.util.FileUtils.validateShareToken;

/**
 * Serves the general link-shortener create page and the {@code /s/{code}} resolver.
 *
 * <p>The {@code s} prefix is a <strong>literal</strong> route segment, not a
 * {@code {prefix}} path variable — deliberately, even though {@link ShortCodeService#DEFAULT_PATH_PREFIX}
 * is meant to become a configurable setting later. A variable first segment
 * (e.g. {@code @GetMapping("/{prefix}/{code}")}) structurally matches <em>any</em> two-segment
 * path, including static assets like {@code /js/app.js} or {@code /css/site.css} — and Spring
 * resolves annotated controllers before it ever consults the static-resource handler, so that
 * pattern would silently 404 every such asset site-wide. Making the prefix configurable
 * without reintroducing that collision needs either a fixed allowlist of literal prefixes or a
 * regex excluding reserved top-level segments (kept in sync with
 * {@link ShortCodeService}'s reserved-word list) — a problem for whenever the prefix setting
 * is added, not solved here.
 *
 * <p>Visit accounting (use-count increment, remaining-uses decrement) intentionally does
 * <em>not</em> happen just from rendering this page — mirrors how {@code /share/{token}}
 * (page view) is separate from {@code /api/file/download/{token}} (the actual byte-serving
 * action that decrements). Viewing the interstitial must not consume a limited-use link;
 * only completing the redirect via {@link #confirm} does.
 */
@Controller
public class ShortLinkViewController {
    private static final String INVALID_SHARE_LINK_VIEW = "invalid-share-link";
    private static final Logger logger = LoggerFactory.getLogger(ShortLinkViewController.class);

    private final ShortLinkRepository shortLinkRepository;
    private final ShortLinkService shortLinkService;
    private final SessionService sessionService;
    private final LinkGuard linkGuard;
    private final UrlNormalizationService urlNormalizationService;
    private final ApplicationSettingsService applicationSettingsService;

    public ShortLinkViewController(ShortLinkRepository shortLinkRepository,
                                   ShortLinkService shortLinkService,
                                   SessionService sessionService,
                                   LinkGuard linkGuard,
                                   UrlNormalizationService urlNormalizationService,
                                   ApplicationSettingsService applicationSettingsService) {
        this.shortLinkRepository = shortLinkRepository;
        this.shortLinkService = shortLinkService;
        this.sessionService = sessionService;
        this.linkGuard = linkGuard;
        this.urlNormalizationService = urlNormalizationService;
        this.applicationSettingsService = applicationSettingsService;
    }

    /**
     * Creation-page gating only — existing links keep resolving at {@code /s/{code}} even
     * after an admin disables the feature, matching how {@code shareLinksEnabled} already
     * behaves (stops minting, doesn't break links already sent to other people).
     */
    @GetMapping("/link/new")
    public String newLinkForm(HttpServletRequest request, Model model) {
        boolean isAdmin = sessionService.hasValidAdminSession(request);
        if (!applicationSettingsService.isShortenerEnabled()
                || (applicationSettingsService.isShortenerAdminOnly() && !isAdmin)) {
            return "redirect:/";
        }
        // Drives the plain-language security notice on the page — only listing
        // protections that are actually active, not a static claim.
        model.addAttribute("shortenerInterstitialMode", applicationSettingsService.getShortenerInterstitialMode());
        model.addAttribute("shortenerDomainRuleMode", applicationSettingsService.getShortenerDomainRuleMode());
        model.addAttribute("reputationCheckEnabled", applicationSettingsService.isReputationCheckEnabled());
        // Hides the custom-alias field for visitors who couldn't use it anyway, rather than
        // showing it and rejecting the submission with an admin-only error — mirrors
        // ShortLinkService's own admin-only check server-side.
        boolean customAliasAllowed = applicationSettingsService.isShortenerCustomAliasEnabled()
                && (!applicationSettingsService.isShortenerCustomAliasAdminOnly() || isAdmin);
        model.addAttribute("customAliasAllowed", customAliasAllowed);
        return "link-new";
    }

    /**
     * Resolves a short code. Upload-share links forward to the existing, unchanged
     * {@code /share/{token}} flow. Redirect links either show an interstitial (default for
     * non-admin visitors) or redirect immediately (admin sessions), consuming the link's
     * use budget only on the path that actually redirects.
     */
    @GetMapping("/" + ShortCodeService.DEFAULT_PATH_PREFIX + "/{code}")
    public String resolve(@PathVariable String code, HttpServletRequest request, Model model) {
        Optional<ShortLink> found = shortLinkRepository.findByCode(code);
        if (found.isEmpty() || !validateShareToken(found.get())) {
            return INVALID_SHARE_LINK_VIEW;
        }
        ShortLink link = found.get();

        if (link instanceof UploadShareLink) {
            return "redirect:/share/" + code;
        }

        RedirectLink redirectLink = (RedirectLink) link;
        boolean isAdmin = sessionService.hasValidAdminSession(request);
        if (!showInterstitial(isAdmin)) {
            // The view and the visit collapse into one step here, so check safety and claim atomically now.
            RequesterInfo info = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
            Optional<ShortLink> resolved = visit(code, request, info);
            if (resolved.isEmpty()) {
                return INVALID_SHARE_LINK_VIEW;
            }
            return redirectTo((RedirectLink) resolved.get());
        }

        if (!linkGuard.checkForRedirect(redirectLink.targetUrl).allowed()) {
            RequesterInfo blockedInfo = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
            shortLinkService.logBlockedVisit(link, blockedInfo.ipAddress(), blockedInfo.userAgent());
            return INVALID_SHARE_LINK_VIEW;
        }

        model.addAttribute("prefix", ShortCodeService.DEFAULT_PATH_PREFIX);
        model.addAttribute("code", code);
        model.addAttribute("targetUrl", redirectLink.targetUrl);
        model.addAttribute("displayUrl", urlNormalizationService.toDisplayForm(redirectLink.targetUrl));
        model.addAttribute("createdAt", redirectLink.createdAt);
        return "short-link-preview";
    }

    /**
     * Confirms a redirect-link interstitial: re-validates, records the visit, and redirects.
     * Only reachable by POST, so the CSRF token proves the request came from a page this
     * application served to the visitor rather than from a link elsewhere.
     */
    @PostMapping("/" + ShortCodeService.DEFAULT_PATH_PREFIX + "/{code}/go")
    public String confirm(@PathVariable String code, HttpServletRequest request, HttpServletResponse response) {
        // Keeps this instance's address from reaching the destination as the referrer.
        response.setHeader("Referrer-Policy", "no-referrer");
        RequesterInfo info = getRequesterInfo(request, applicationSettingsService.isTrustedProxyEnabled());
        Optional<ShortLink> resolved = visit(code, request, info);
        if (resolved.isEmpty()) {
            return INVALID_SHARE_LINK_VIEW;
        }
        ShortLink link = resolved.get();
        if (link instanceof UploadShareLink) {
            return "redirect:/share/" + code;
        }
        return redirectTo((RedirectLink) link);
    }

    /** A plain visit to the confirm URL goes through the resolver, which applies the interstitial mode. */
    @GetMapping("/" + ShortCodeService.DEFAULT_PATH_PREFIX + "/{code}/go")
    public String confirmWithoutToken() {
        return "redirect:/" + ShortCodeService.DEFAULT_PATH_PREFIX + "/{code}";
    }

    private static String redirectTo(RedirectLink link) {
        return "redirect:" + URI.create(link.targetUrl).toASCIIString();
    }

    /** Resolves a link that is about to redirect; only a {@code HEAD} request leaves its use budget untouched. */
    private Optional<ShortLink> visit(String code, HttpServletRequest request, RequesterInfo info) {
        return HttpMethod.HEAD.matches(request.getMethod())
                ? shortLinkService.resolveWithoutRecordingVisit(code, info.ipAddress(), info.userAgent())
                : shortLinkService.resolveAndRecordVisit(code, info.ipAddress(), info.userAgent());
    }

    /**
     * @return whether the interstitial should be shown, per {@code shortenerInterstitialMode}
     *         ({@code ALWAYS}, {@code NEVER}, or the default {@code NON_ADMIN} — skip only
     *         for admin sessions)
     */
    private boolean showInterstitial(boolean isAdmin) {
        String mode = applicationSettingsService.getShortenerInterstitialMode();
        return switch (mode == null ? "NON_ADMIN" : mode) {
            case "ALWAYS" -> true;
            case "NEVER" -> false;
            default -> !isAdmin;
        };
    }
}
