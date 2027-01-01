package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.model.EventType;
import org.springframework.mock.web.MockHttpSession;

import java.io.IOException;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

class UploadAccessControlTest extends ControllerTestSupport {

    private static final String PASSWORD = "edit-pw";

    private Paste editOnlyPaste() throws IOException {
        ensureAdminPasswordSet();
        return createPaste("notes.txt", "content", PASSWORD, false, true);
    }

    private Paste agedEditOnlyPaste(boolean immutable) throws IOException {
        ensureAdminPasswordSet();
        Paste paste = createPaste("notes.txt", "content", PASSWORD, immutable, true);
        paste.uploadDate = LocalDate.now().minusDays(10);
        return pasteRepository.save(paste);
    }

    private Paste reload(Paste paste) {
        return pasteRepository.findById(paste.id).orElseThrow();
    }

    private void postMutations(Paste paste, MockHttpSession session) throws Exception {
        mockMvc.perform(post("/file/extend/" + paste.uuid).session(session).with(csrf()));
        mockMvc.perform(post("/file/keep-indefinitely/" + paste.uuid).session(session).with(csrf())
                .param("keepIndefinitely", "true"));
        mockMvc.perform(post("/file/toggle-hidden/" + paste.uuid).session(session).with(csrf()));
    }

    private void assertUnchanged(Paste paste) {
        Paste after = reload(paste);
        assertEquals(paste.uploadDate, after.uploadDate);
        assertFalse(after.keepIndefinitely);
        assertTrue(after.hidden);
    }

    private void assertMutated(Paste paste) {
        Paste after = reload(paste);
        assertEquals(LocalDate.now(), after.uploadDate);
        assertTrue(after.keepIndefinitely);
        assertFalse(after.hidden);
    }

    @Test
    void editOnlyPaste_isViewableWithoutPassword() throws Exception {
        Paste paste = editOnlyPaste();
        mockMvc.perform(get("/file/" + paste.uuid))
                .andExpect(status().isOk())
                .andExpect(view().name("pasteView"));
    }

    @Test
    void history_editOnlyPaste_anonymousIsSentToPasswordPage() throws Exception {
        Paste paste = editOnlyPaste();
        mockMvc.perform(get("/file/history/" + paste.uuid))
                .andExpect(redirectedUrl("/file/password/" + paste.uuid));
    }

    @Test
    void history_deletedEditOnlyPaste_anonymousIsSentToPasswordPage() throws Exception {
        Paste paste = editOnlyPaste();
        paste.deleted = true;
        pasteRepository.save(paste);
        mockMvc.perform(get("/file/history/" + paste.uuid))
                .andExpect(redirectedUrl("/file/password/" + paste.uuid));
    }

    @Test
    void history_editOnlyPaste_sessionForAnotherUploadIsRejected() throws Exception {
        Paste paste = editOnlyPaste();
        Paste other = editOnlyPaste();
        mockMvc.perform(get("/file/history/" + paste.uuid).session(fileSession(other.uuid, PASSWORD)))
                .andExpect(redirectedUrl("/file/password/" + paste.uuid));
    }

    @Test
    void history_editOnlyPaste_passwordHolderAndAdminCanRead() throws Exception {
        Paste paste = editOnlyPaste();
        mockMvc.perform(get("/file/history/" + paste.uuid).session(fileSession(paste.uuid, PASSWORD)))
                .andExpect(view().name("file-history"));
        mockMvc.perform(get("/file/history/" + paste.uuid).session(adminSession()))
                .andExpect(view().name("file-history"));
    }

    @Test
    void mutations_editOnlyPaste_anonymousChangesNothing() throws Exception {
        Paste paste = agedEditOnlyPaste(false);
        postMutations(paste, anonymousSession());
        assertUnchanged(paste);
    }

    @Test
    void mutations_editOnlyPaste_sessionForAnotherUploadChangesNothing() throws Exception {
        Paste paste = agedEditOnlyPaste(false);
        Paste other = editOnlyPaste();
        postMutations(paste, fileSession(other.uuid, PASSWORD));
        assertUnchanged(paste);
    }

    @Test
    void mutations_immutableEditOnlyPaste_passwordHolderCanManage() throws Exception {
        Paste paste = agedEditOnlyPaste(true);
        postMutations(paste, fileSession(paste.uuid, PASSWORD));
        assertMutated(paste);
    }

    @Test
    void mutations_editOnlyPaste_adminCanManage() throws Exception {
        Paste paste = agedEditOnlyPaste(false);
        postMutations(paste, adminSession());
        assertMutated(paste);
    }

    @Test
    void share_deletedUpload_isRefused() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createDeletedFile("gone.txt", "hi".getBytes());
        long before = shareTokenRepository.count();
        mockMvc.perform(post("/api/file/share/" + file.uuid).with(csrf()))
                .andExpect(status().isBadRequest());
        assertEquals(before, shareTokenRepository.count());
    }

    @Test
    void share_deletedPasswordUpload_isRefusedForPasswordHolder() throws Exception {
        Paste paste = editOnlyPaste();
        paste.deleted = true;
        pasteRepository.save(paste);
        long before = shareTokenRepository.count();
        mockMvc.perform(post("/api/file/share/" + paste.uuid).session(fileSession(paste.uuid, PASSWORD)).with(csrf()))
                .andExpect(status().isBadRequest());
        assertEquals(before, shareTokenRepository.count());
    }

    @Test
    void sharePage_forDeletedUpload_isInvalid() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createDeletedFile("gone.txt", "hi".getBytes());
        UploadShareLink link = createShareToken(file, null, null);
        mockMvc.perform(get("/share/" + link.code))
                .andExpect(view().name("invalid-share-link"));
    }

    @Test
    void passwordPage_deletedUpload_doesNotShowName() throws Exception {
        Paste paste = editOnlyPaste();
        paste.deleted = true;
        pasteRepository.save(paste);
        mockMvc.perform(get("/file/password/" + paste.uuid))
                .andExpect(status().isOk())
                .andExpect(model().attributeDoesNotExist("fileName"));
    }

    @Test
    void logout_withoutAdminSession_writesNoAuditRow() throws Exception {
        ensureAdminPasswordSet();
        long before = activityLogRepository.countByEventType(EventType.ADMIN_LOGOUT);
        mockMvc.perform(post("/admin/logout").with(csrf()))
                .andExpect(redirectedUrl("/"));
        assertEquals(before, activityLogRepository.countByEventType(EventType.ADMIN_LOGOUT));
    }

    @Test
    void logout_withAdminSession_writesOneAuditRow() throws Exception {
        MockHttpSession session = adminSession();
        long before = activityLogRepository.countByEventType(EventType.ADMIN_LOGOUT);
        mockMvc.perform(post("/admin/logout").session(session).with(csrf()));
        assertEquals(before + 1, activityLogRepository.countByEventType(EventType.ADMIN_LOGOUT));
    }
}
