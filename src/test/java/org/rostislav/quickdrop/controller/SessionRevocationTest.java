package org.rostislav.quickdrop.controller;

import jakarta.servlet.http.HttpSessionEvent;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Logins must stop working once the password behind them changes, and every login
 * must move the caller to a new session id.
 */
class SessionRevocationTest extends ControllerTestSupport {

    @Test
    void pastePasswordChange_endsOtherSessionsAndKeepsTheEditorsWorking() throws Exception {
        ensureAdminPasswordSet();
        Paste paste = createEncryptedPaste("rotate-me", "original", "old-pw");
        MockHttpSession editor = fileLogin(paste.uuid, "old-pw");
        MockHttpSession other = fileLogin(paste.uuid, "old-pw");

        editPaste(editor, paste.uuid, "rotated", "new-pw")
                .andExpect(redirectedUrl("/file/" + paste.uuid));
        String hashAfterChange = pasteRepository.findByUUID(paste.uuid).orElseThrow().passwordHash;

        editPaste(other, paste.uuid, "overwritten", null)
                .andExpect(redirectedUrl("/file/password/" + paste.uuid));
        editPaste(other, paste.uuid, "taken over", "attacker-pw")
                .andExpect(redirectedUrl("/file/password/" + paste.uuid));

        assertEquals(hashAfterChange, pasteRepository.findByUUID(paste.uuid).orElseThrow().passwordHash);
        mockMvc.perform(get("/file/" + paste.uuid).session(editor))
                .andExpect(status().isOk())
                .andExpect(model().attribute("pasteContent", "rotated"));

        editPaste(editor, paste.uuid, "edited again", null)
                .andExpect(redirectedUrl("/file/" + paste.uuid));
        mockMvc.perform(get("/file/" + paste.uuid).session(fileLogin(paste.uuid, "new-pw")))
                .andExpect(model().attribute("pasteContent", "edited again"));
    }

    @Test
    @DirtiesContext
    void adminPasswordChange_endsOtherAdminSessions() throws Exception {
        assertAdminPasswordChangeEndsOtherAdminSessions("/admin/save");
    }

    @Test
    @DirtiesContext
    void adminPasswordChangeThroughApi_endsOtherAdminSessions() throws Exception {
        assertAdminPasswordChangeEndsOtherAdminSessions("/admin/api/save");
    }

    private void assertAdminPasswordChangeEndsOtherAdminSessions(String saveUrl) throws Exception {
        MockHttpSession changer = adminSession();
        MockHttpSession other = adminSession();

        mockMvc.perform(settingsForm(saveUrl, changer).param("adminPassword", "a-new-admin-password"));

        mockMvc.perform(get("/admin/settings").session(changer))
                .andExpect(status().isOk());
        mockMvc.perform(get("/admin/settings").session(other))
                .andExpect(redirectedUrl("/admin/password"));
    }

    @Test
    @DirtiesContext
    void appPasswordChange_endsOtherAppAndAdminSessions() throws Exception {
        assertAppPasswordChangeEndsOtherSessions("/admin/save");
    }

    @Test
    @DirtiesContext
    void appPasswordChangeThroughApi_endsOtherAppAndAdminSessions() throws Exception {
        assertAppPasswordChangeEndsOtherSessions("/admin/api/save");
    }

    private void assertAppPasswordChangeEndsOtherSessions(String saveUrl) throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> {
            s.setAppPasswordEnabled(true);
            s.setAppPasswordHash(passwordEncoder.encode("old-app-pw"));
        });
        MockHttpSession changer = appLogin("old-app-pw");
        changer.setAttribute("admin-session-token", adminSession().getAttribute("admin-session-token"));
        MockHttpSession otherUser = appLogin("old-app-pw");
        MockHttpSession otherAdmin = adminSession();
        mockMvc.perform(get("/file/upload").session(otherUser))
                .andExpect(status().isOk());

        mockMvc.perform(settingsForm(saveUrl, changer)
                .param("appPasswordEnabled", "true")
                .param("appPassword", "new-app-pw"));

        mockMvc.perform(get("/admin/settings").session(changer))
                .andExpect(status().isOk());
        mockMvc.perform(get("/file/upload").session(otherUser))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/password/login"));
        assertFalse(sessionService.validateAdminToken((String) otherAdmin.getAttribute("admin-session-token")));
        mockMvc.perform(get("/file/upload").session(appLogin("new-app-pw")))
                .andExpect(status().isOk());
    }

    @Test
    @DirtiesContext
    void savingSettingsWithoutAPasswordKeepsOtherSessions() throws Exception {
        ensureAdminPasswordSet();
        updateSettings(s -> {
            s.setAppPasswordEnabled(true);
            s.setAppPasswordHash(passwordEncoder.encode("old-app-pw"));
        });
        MockHttpSession changer = appLogin("old-app-pw");
        changer.setAttribute("admin-session-token", adminSession().getAttribute("admin-session-token"));
        MockHttpSession otherUser = appLogin("old-app-pw");
        MockHttpSession otherAdmin = adminSession();

        mockMvc.perform(settingsForm("/admin/save", changer).param("appPasswordEnabled", "true"))
                .andExpect(redirectedUrl("settings"));

        mockMvc.perform(get("/file/upload").session(otherUser))
                .andExpect(status().isOk());
        assertTrue(sessionService.validateAdminToken((String) otherAdmin.getAttribute("admin-session-token")));
    }

    @Test
    void adminLogin_rotatesSessionId() throws Exception {
        ensureAdminPasswordSet();
        MockHttpSession session = new MockHttpSession();
        String idBefore = session.getId();

        mockMvc.perform(post("/admin/password").with(csrf()).session(session).param("password", ADMIN_PASSWORD))
                .andExpect(redirectedUrl("dashboard"));

        assertNotEquals(idBefore, session.getId());
        String token = (String) session.getAttribute("admin-session-token");
        assertTrue(sessionService.validateAdminToken(token));
        sessionService.sessionDestroyed(new HttpSessionEvent(session));
        assertFalse(sessionService.validateAdminToken(token));
    }

    @Test
    void filePassword_rotatesSessionId() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("a.txt", "hello".getBytes(), "file-pw");
        MockHttpSession session = new MockHttpSession();
        String idBefore = session.getId();

        mockMvc.perform(post("/file/password").with(csrf()).session(session)
                        .param("uuid", file.uuid).param("password", "file-pw"))
                .andExpect(redirectedUrl("/file/" + file.uuid));

        assertNotEquals(idBefore, session.getId());
        String token = (String) session.getAttribute("file-session-token");
        assertTrue(sessionService.validateFileSessionToken(token, file.uuid));
        sessionService.sessionDestroyed(new HttpSessionEvent(session));
        assertFalse(sessionService.validateFileSessionToken(token, file.uuid));
    }

    @Test
    void shareKeyAuth_rotatesSessionId() throws Exception {
        ensureAdminPasswordSet();
        UploadShareLink link = createKeyedShareLink("share-key");
        MockHttpSession session = new MockHttpSession();
        String idBefore = session.getId();

        mockMvc.perform(post("/share/" + link.code + "/auth").with(csrf()).session(session).param("key", "share-key"))
                .andExpect(status().isOk());

        assertNotEquals(idBefore, session.getId());
        assertEquals("share-key", session.getAttribute("share-key-" + link.code));
    }

    @Test
    void shareKeyInQuery_rotatesSessionId() throws Exception {
        ensureAdminPasswordSet();
        UploadShareLink link = createKeyedShareLink("share-key");
        MockHttpSession session = new MockHttpSession();
        String idBefore = session.getId();

        mockMvc.perform(get("/share/" + link.code).session(session).param("key", "share-key"))
                .andExpect(status().isOk());

        assertNotEquals(idBefore, session.getId());
        assertEquals("share-key", session.getAttribute("share-key-" + link.code));
    }

    private UploadShareLink createKeyedShareLink(String key) throws Exception {
        StoredFile file = createFile("a.txt", "hello".getBytes());
        UploadShareLink link = createShareToken(file, null, null);
        link.shareKeyHash = passwordEncoder.encode(key);
        return shareTokenRepository.save(link);
    }

    /** Goes through the real endpoint so the content is actually encrypted on disk. */
    private Paste createEncryptedPaste(String title, String content, String password) throws Exception {
        String location = mockMvc.perform(post("/file/paste").with(csrf())
                        .param("title", title).param("content", content)
                        .param("syntax", "text").param("password", password))
                .andExpect(status().is3xxRedirection())
                .andReturn().getResponse().getRedirectedUrl();
        Paste paste = pasteRepository.findByUUID(location.substring("/file/".length())).orElseThrow();
        assertTrue(paste.encrypted);
        return paste;
    }

    private MockHttpSession fileLogin(String uuid, String password) throws Exception {
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/file/password").with(csrf()).session(session)
                        .param("uuid", uuid).param("password", password))
                .andExpect(redirectedUrl("/file/" + uuid));
        return session;
    }

    private MockHttpSession appLogin(String password) throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/password/login").with(csrf()).param("password", password))
                .andExpect(redirectedUrl("/"))
                .andReturn().getRequest().getSession(false);
    }

    private org.springframework.test.web.servlet.ResultActions editPaste(MockHttpSession session, String uuid,
                                                                         String content, String password) throws Exception {
        MockHttpServletRequestBuilder request = post("/file/paste/edit/" + uuid).with(csrf()).session(session)
                .param("title", "note").param("content", content).param("syntax", "text")
                .param("version", String.valueOf(pasteRepository.findByUUID(uuid).orElseThrow().version));
        if (password != null) {
            request.param("password", password);
        }
        return mockMvc.perform(request);
    }

    /** Echoes the default flags, since an omitted boolean binds to false and is persisted. */
    private MockHttpServletRequestBuilder settingsForm(String url, MockHttpSession session) {
        return post(url).session(session).with(csrf())
                .param("maxFileSize", "1024")
                .param("maxFileLifeTime", "30")
                .param("fileStoragePath", storageDir.toString())
                .param("fileDeletionCron", "0 0 2 * * *")
                .param("backupCron", "0 0 4 * * *")
                .param("maxBackups", "7")
                .param("sessionLifeTime", "30")
                .param("maxPreviewSizeBytes", "5")
                .param("isFileListPageEnabled", "true")
                .param("isAdminDashboardButtonEnabled", "true")
                .param("encryptionEnabled", "true")
                .param("uploadPasswordEnabled", "true")
                .param("previewEnabled", "true")
                .param("shareLinksEnabled", "true")
                .param("uploadEnabled", "true")
                .param("pastebinEnabled", "true");
    }
}
