package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.service.ShortLinkService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ShortLinkViewControllerTest extends ControllerTestSupport {

    @Autowired
    private ShortLinkService shortLinkService;

    @Test
    void newLinkForm_returns200() throws Exception {
        ensureAdminPasswordSet();
        mockMvc.perform(get("/link/new"))
                .andExpect(status().isOk())
                .andExpect(view().name("link-new"));
    }

    @Test
    @DirtiesContext
    void newLinkForm_shortenerDisabled_redirectsHome() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerEnabled(false));
        mockMvc.perform(get("/link/new"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
    }

    @Test
    @DirtiesContext
    void newLinkForm_adminOnly_blocksNonAdminSession() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerAdminOnly(true));
        mockMvc.perform(get("/link/new"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
    }

    @Test
    @DirtiesContext
    void newLinkForm_adminOnly_adminSessionStillAllowed() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerAdminOnly(true));
        mockMvc.perform(get("/link/new").session(adminSession()))
                .andExpect(status().isOk())
                .andExpect(view().name("link-new"));
    }

    @Test
    @DirtiesContext
    void resolve_redirectLink_existingLinkStillResolvesAfterShortenerDisabled() throws Exception {
        // Disabling stops minting new links; it must not break links already sent to
        // other people -- matches how shareLinksEnabled already behaves.
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/still-works", null, null, null, false, "127.0.0.1");
        updateSettings(s -> s.setShortenerEnabled(false));

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().isOk())
                .andExpect(view().name("short-link-preview"));
    }

    @Test
    @DirtiesContext
    void resolve_interstitialModeAlways_showsInterstitialEvenForAdmin() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("ALWAYS"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/always-preview", null, null, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code).session(adminSession()))
                .andExpect(status().isOk())
                .andExpect(view().name("short-link-preview"));
    }

    @Test
    @DirtiesContext
    void resolve_interstitialModeNever_redirectsImmediatelyForNonAdmin() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("NEVER"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/no-preview", null, null, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://example.com/no-preview"));
    }

    @Test
    @DirtiesContext
    void resolve_domainBlocklist_blocksAnAlreadyCreatedLink() throws Exception {
        // The blocklist must apply on resolve too, not just at creation time -- an admin
        // can blocklist a domain after links to it already exist.
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/will-be-blocked", null, null, null, false, "127.0.0.1");
        updateSettings(s -> {
            s.setShortenerDomainRuleMode("BLOCKLIST");
            s.setShortenerDomainRules("example.com");
        });

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().isOk())
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    void resolve_wrongPrefix_returns404() throws Exception {
        ensureAdminPasswordSet();
        mockMvc.perform(get("/wrong-prefix/anything"))
                .andExpect(status().isNotFound());
    }

    @Test
    void resolve_unknownCode_showsInvalidLink() throws Exception {
        ensureAdminPasswordSet();
        mockMvc.perform(get("/s/does-not-exist"))
                .andExpect(status().isOk())
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    void resolve_uploadShareLink_forwardsToShareRoute() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("a.txt", "hi".getBytes());
        UploadShareLink token = createShareToken(file, null, null);

        mockMvc.perform(get("/s/" + token.code))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/share/" + token.code));
    }

    @Test
    void resolve_redirectLink_nonAdmin_showsInterstitialWithoutConsuming() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/view-test", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().isOk())
                .andExpect(view().name("short-link-preview"))
                .andExpect(model().attribute("displayUrl", "example.com/view-test"));

        assertEquals(1, shareTokenRepository.findById(link.getId()).orElseThrow().remainingUses,
                "viewing the interstitial must not consume the use budget");
    }

    @Test
    void resolve_redirectLink_adminSession_redirectsImmediatelyAndConsumes() throws Exception {
        ensureAdminPasswordSet();
        MockHttpSession session = adminSession();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/admin-test", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code).session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://example.com/admin-test"));

        assertEquals(0, shareTokenRepository.findById(link.getId()).orElseThrow().remainingUses);
    }

    @Test
    void confirm_validCode_redirectsAndConsumesUse() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/go-test", null, null, null, false, "127.0.0.1");

        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://example.com/go-test"));

        assertEquals(1, shareTokenRepository.findById(link.getId()).orElseThrow().useCount);
    }

    @Test
    void confirm_unknownCode_showsInvalidLink() throws Exception {
        ensureAdminPasswordSet();
        mockMvc.perform(post("/s/does-not-exist/go").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    void confirm_exhaustedLink_showsInvalidLinkOnSecondVisit() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "example.com/single-use", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf())).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    void confirm_uploadShareLink_redirectsWithoutConsumingUses() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("limited.txt", "hi".getBytes());
        UploadShareLink token = createShareToken(file, null, 1);

        mockMvc.perform(post("/s/" + token.code + "/go").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/share/" + token.code));

        assertEquals(1, shareTokenRepository.findUploadLinkById(token.getId()).orElseThrow().remainingUses,
                "visiting /s/{code}/go for an upload share link must not decrement remainingUses");
    }

    @Test
    @DirtiesContext
    void confirm_recordsRequesterInfoWhenClickLoggingEnabled() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerClickLoggingEnabled(true));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/audit-go", null, null, null, false, "127.0.0.1");

        mockMvc.perform(post("/s/" + link.code + "/go")
                        .with(csrf())
                        .with(req -> {
                            req.setRemoteAddr("198.51.100.42");
                            return req;
                        })
                        .header("User-Agent", "QuickDropTestAgent/1.0"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://93.184.216.34/audit-go"));

        boolean logged = activityLogRepository.findAll().stream()
                .anyMatch(log -> log.getEventType() == org.rostislav.quickdrop.model.EventType.SHORTLINK_VISIT
                        && "198.51.100.42".equals(log.getIpAddress())
                        && "QuickDropTestAgent/1.0".equals(log.getUserAgent()));
        org.junit.jupiter.api.Assertions.assertTrue(logged,
                "expected SHORTLINK_VISIT audit log entry with requester IP and User-Agent");
    }

    @Test
    @DirtiesContext
    void resolve_interstitialModeNever_secondRequestShowsInvalidLink() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("NEVER"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/single-direct", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("https://93.184.216.34/single-direct"));

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().isOk())
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    @DirtiesContext
    void confirm_plainGet_showsPreviewFirstWithoutConsuming() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("ALWAYS"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/guarded", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code + "/go"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/s/" + link.code));

        RedirectLink reloaded = shareTokenRepository.findRedirectLinkById(link.getId()).orElseThrow();
        assertEquals(1, reloaded.remainingUses);
        assertEquals(0, reloaded.useCount);
    }

    @Test
    void confirm_postWithoutCsrfToken_isForbiddenWithoutConsuming() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/forged", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(post("/s/" + link.code + "/go"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf().useInvalidToken()))
                .andExpect(status().isForbidden());

        assertEquals(1, shareTokenRepository.findById(link.getId()).orElseThrow().remainingUses);
    }

    @Test
    void preview_continueButtonPostsWithCsrfToken() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/form", null, null, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(
                        "method=\"post\" action=\"/s/" + link.code + "/go\"")))
                .andExpect(content().string(containsString("name=\"_csrf\"")));
    }

    @Test
    void confirm_sendsNoReferrerToTheDestination() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/referrer", null, null, null, false, "127.0.0.1");

        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }

    @Test
    @DirtiesContext
    void resolve_nonAsciiDestination_redirectsToPercentEncodedUrl() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> s.setShortenerInterstitialMode("NEVER"));
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/wiki/Пример?q=é#Ω", null, 1, null, false, "127.0.0.1");

        mockMvc.perform(get("/s/" + link.code))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "https://93.184.216.34/wiki/%D0%9F%D1%80%D0%B8%D0%BC%D0%B5%D1%80?q=%C3%A9#%CE%A9"));
    }

    @Test
    void confirm_storedUnencodedDestination_redirectsToPercentEncodedUrl() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = shortLinkService.createRedirectLink(
                "https://93.184.216.34/stored", null, null, null, false, "127.0.0.1");
        link.targetUrl = "https://93.184.216.34/wiki/Пример%20a";
        shareTokenRepository.save(link);

        mockMvc.perform(post("/s/" + link.code + "/go").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "https://93.184.216.34/wiki/%D0%9F%D1%80%D0%B8%D0%BC%D0%B5%D1%80%20a"));
    }
}
