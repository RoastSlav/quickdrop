package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.service.PasteService;
import org.rostislav.quickdrop.storage.StorageBackend;
import org.rostislav.quickdrop.support.FakeWebDavServer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PasteEditTest extends ControllerTestSupport {

    @Autowired
    private PasteService pasteService;

    private FakeWebDavServer webDav;

    @BeforeEach
    void defaultSettings() {
        ensureAdminPasswordSet();
        updateSettings(s -> {
            s.setStorageBackend(StorageBackend.LOCAL);
            s.setEncryptionEnabled(true);
            s.setUploadPasswordEnabled(true);
            s.setKeepIndefinitelyAdminOnly(false);
        });
    }

    @AfterEach
    void restoreSettings() {
        defaultSettings();
        if (webDav != null) {
            webDav.close();
        }
    }

    @Test
    void pasteOnRemoteBackendCanBeReadAndEdited() throws Exception {
        useWebDav();
        Upload paste = create("first version", null);
        assertEquals("first version", content(paste.uuid, null));

        MvcResult result = save(adminSession(), paste.uuid, "second version", 0);

        assertSaved(result, paste.uuid);
        assertEquals("second version", content(paste.uuid, null));
        assertEquals(1, webDav.objects.size(), "no temporary objects may be left behind");
        assertFalse(Files.exists(storageDir.resolve(paste.uuid)));
    }

    @Test
    void failedWriteLeavesTheStoredContentInPlace() throws Exception {
        useWebDav();
        Upload paste = create("first version", null);
        webDav.failWrites = true;

        MvcResult result = save(adminSession(), paste.uuid, "second version", 0);

        assertRejected(result, paste.uuid);
        assertEquals("first version", content(paste.uuid, null));
    }

    @Test
    void encryptedPasteStaysEncryptedAfterEncryptionIsSwitchedOff() throws Exception {
        Upload paste = create("classified", "pw");
        updateSettings(s -> s.setEncryptionEnabled(false));

        assertSaved(save(fileSession(paste.uuid, "pw"), paste.uuid, "still classified", 0), paste.uuid);

        assertTrue(reload(paste.uuid).encrypted);
        assertFalse(new String(Files.readAllBytes(storageDir.resolve(paste.uuid)), StandardCharsets.ISO_8859_1)
                .contains("classified"));
        assertEquals("still classified", content(paste.uuid, "pw"));
    }

    @Test
    void editByVisitorKeepsAdminSetKeepIndefinitely() throws Exception {
        Upload paste = create("text", "pw");
        Paste stored = reload(paste.uuid);
        stored.keepIndefinitely = true;
        pasteRepository.save(stored);
        updateSettings(s -> s.setKeepIndefinitelyAdminOnly(true));

        assertSaved(save(fileSession(paste.uuid, "pw"), paste.uuid, "text 2", 0), paste.uuid);

        assertTrue(reload(paste.uuid).keepIndefinitely);
    }

    @Test
    void addingAPasswordRemovesShareLinks() throws Exception {
        Upload paste = create("text", null);
        createShareToken(paste, null, null);

        assertSaved(save(adminSession(), post("/file/paste/edit/" + paste.uuid)
                .param("password", "new-pw"), "text", 0), paste.uuid);

        assertTrue(shareTokenRepository.findAllByFile(reload(paste.uuid)).isEmpty());
    }

    @Test
    void changingEncryptedContentRemovesShareLinks() throws Exception {
        Upload paste = create("keep this, remove that", "pw");
        createShareToken(paste, null, null);

        assertSaved(save(fileSession(paste.uuid, "pw"), paste.uuid, "keep this", 0), paste.uuid);

        assertTrue(shareTokenRepository.findAllByFile(reload(paste.uuid)).isEmpty());
    }

    @Test
    void shareLinksSurviveEditsThatDoNotAffectThem() throws Exception {
        Upload encrypted = create("same text", "pw");
        createShareToken(encrypted, null, null);
        assertSaved(save(fileSession(encrypted.uuid, "pw"), encrypted.uuid, "same text", 0), encrypted.uuid);
        assertEquals(1, shareTokenRepository.findAllByFile(reload(encrypted.uuid)).size());

        Upload plain = create("old", null);
        createShareToken(plain, null, null);
        assertSaved(save(adminSession(), plain.uuid, "new", 0), plain.uuid);
        assertEquals(1, shareTokenRepository.findAllByFile(reload(plain.uuid)).size());
    }

    @Test
    void saveFromAnOutdatedEditorIsRejectedAndKeepsTheSubmittedText() throws Exception {
        Upload paste = create("original", null);
        MockHttpSession session = adminSession();
        assertSaved(save(session, paste.uuid, "first editor", 0), paste.uuid);

        MvcResult stale = save(session, paste.uuid, "second editor", 0);

        assertRejected(stale, paste.uuid);
        assertEquals("first editor", content(paste.uuid, null));
        MvcResult editor = mockMvc.perform(get("/file/paste/edit/" + paste.uuid).session(session)
                        .flashAttrs(stale.getFlashMap()))
                .andReturn();
        String html = editor.getResponse().getContentAsString();
        assertTrue(html.contains("changed since you opened it"), "the editor must explain the rejection");
        assertTrue(html.contains("second editor"), "the rejected text must not be lost");
        assertTrue(html.contains("name=\"version\" value=\"0\""), "saving again must not overwrite the newer content");
    }

    @Test
    void editorCarriesTheCurrentVersion() throws Exception {
        Upload paste = create("original", null);
        MockHttpSession session = adminSession();
        assertSaved(save(session, paste.uuid, "next", 0), paste.uuid);

        String html = mockMvc.perform(get("/file/paste/edit/" + paste.uuid).session(session))
                .andReturn().getResponse().getContentAsString();

        assertTrue(html.contains("name=\"version\" value=\"1\""));
    }

    private void useWebDav() throws Exception {
        webDav = new FakeWebDavServer();
        updateSettings(s -> {
            s.setStorageBackend(StorageBackend.WEBDAV);
            s.setWebDavUrl(webDav.url());
        });
    }

    private Upload create(String text, String password) throws Exception {
        return pasteService.createPaste("note", text, "text", false, password, false, false,
                new MockHttpServletRequest());
    }

    private Paste reload(String uuid) {
        return pasteRepository.findByUUID(uuid).orElseThrow();
    }

    private String content(String uuid, String password) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (password != null) {
            request.getSession(true).setAttribute("file-session-token",
                    fileSession(uuid, password).getAttribute("file-session-token"));
        }
        return pasteService.getPasteContent(uuid, request);
    }

    private MvcResult save(MockHttpSession session, String uuid, String text, int version) throws Exception {
        return save(session, post("/file/paste/edit/" + uuid), text, version);
    }

    private MvcResult save(MockHttpSession session, MockHttpServletRequestBuilder request,
                           String text, int version) throws Exception {
        return mockMvc.perform(request.with(csrf()).session(session)
                        .param("title", "note")
                        .param("content", text)
                        .param("syntax", "text")
                        .param("version", String.valueOf(version)))
                .andReturn();
    }

    private static void assertSaved(MvcResult result, String uuid) {
        assertEquals("/file/" + uuid, result.getResponse().getRedirectedUrl());
    }

    private static void assertRejected(MvcResult result, String uuid) {
        assertEquals("/file/paste/edit/" + uuid, result.getResponse().getRedirectedUrl());
    }
}
