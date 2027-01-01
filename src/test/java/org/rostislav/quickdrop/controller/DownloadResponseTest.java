package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.entity.RedirectLink;
import org.rostislav.quickdrop.entity.ShortLink;
import org.rostislav.quickdrop.entity.StoredFile;
import org.rostislav.quickdrop.entity.UploadShareLink;
import org.rostislav.quickdrop.model.EventType;
import org.rostislav.quickdrop.service.ShortLinkService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;

import java.io.IOException;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Headers of download and preview responses, and the side effects of {@code HEAD} requests
 * on routes that spend a link use or record a download or view.
 */
class DownloadResponseTest extends ControllerTestSupport {

    private static final String NON_ASCII_NAME = "Отчет за май (final).txt";
    private static final String NON_ASCII_ENCODED =
            "filename*=UTF-8''%D0%9E%D1%82%D1%87%D0%B5%D1%82%20%D0%B7%D0%B0%20%D0%BC%D0%B0%D0%B9%20%28final%29.txt";
    private static final String QUOTED_NAME = "say \"cheese\" ü.txt";

    @Autowired
    private ShortLinkService shortLinkService;

    @Test
    void download_nonAsciiName_isSentAsRfc5987Filename() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile(NON_ASCII_NAME, "data".getBytes());

        assertFilename(perform(get("/file/download/" + file.uuid)), "attachment", NON_ASCII_NAME, NON_ASCII_ENCODED);
    }

    @Test
    void shareDownload_nonAsciiName_isSentAsRfc5987Filename() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile(NON_ASCII_NAME, "data".getBytes());
        UploadShareLink token = createShareToken(file, null, null);

        assertFilename(perform(get("/api/file/download/" + token.code)), "attachment", NON_ASCII_NAME, NON_ASCII_ENCODED);
    }

    @Test
    void preview_nameWithQuoteAndNonAscii_keepsTheName() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile(QUOTED_NAME, "data".getBytes());

        assertFilename(perform(get("/file/preview/" + file.uuid)), "inline", QUOTED_NAME,
                "filename*=UTF-8''say%20%22cheese%22%20%C3%BC.txt");
    }

    @Test
    void headOnDownload_returnsHeadersWithoutLoggingADownload() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("report.txt", "hello".getBytes());

        MockHttpServletResponse response = perform(head("/file/download/" + file.uuid));

        assertEquals(200, response.getStatus());
        assertEquals(0, activityLogRepository.countByFileAndType(file.uuid, EventType.DOWNLOAD));
        assertFilename(response, "attachment", "report.txt", "filename*=UTF-8''report.txt");
        assertEquals("5", response.getHeader("Content-Length"));
        assertEquals("application/octet-stream", response.getContentType());
        assertEquals(0, response.getContentAsByteArray().length);
    }

    @Test
    void headOnDownload_missingContent_returns404() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("report.txt", "hello".getBytes());
        Files.delete(storageDir.resolve(file.uuid));

        assertEquals(404, perform(head("/file/download/" + file.uuid)).getStatus());
    }

    @Test
    void headOnLimitedShareDownload_doesNotSpendAUse() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("once.txt", "hello".getBytes());
        UploadShareLink token = createShareToken(file, null, 1);

        MockHttpServletResponse response = perform(head("/api/file/download/" + token.code));

        assertEquals(200, response.getStatus());
        assertEquals(1, remainingUses(token));
        assertEquals(0, activityLogRepository.countByFileAndType(file.uuid, EventType.SHARE_DOWNLOAD));
        assertFilename(response, "attachment", "once.txt", "filename*=UTF-8''once.txt");
        assertEquals("application/octet-stream", response.getContentType());
        assertEquals(0, response.getContentAsByteArray().length);

        MockHttpServletResponse download = perform(get("/api/file/download/" + token.code));
        assertEquals(200, download.getStatus());
        assertEquals("hello", download.getContentAsString());
    }

    @Test
    void headOnEncryptedShareDownload_doesNotSpendAUse() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("secret.txt", "hello".getBytes(), "filepw");
        UploadShareLink token = createEncryptedShareToken(file);
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("share-key-" + token.code, "share-key");

        MockHttpServletResponse response = perform(head("/api/file/download/" + token.code).session(session));

        assertEquals(200, response.getStatus());
        assertEquals(1, remainingUses(token));
        assertEquals(0, activityLogRepository.countByFileAndType(file.uuid, EventType.SHARE_DOWNLOAD));
        assertFilename(response, "attachment", "secret.txt", "filename*=UTF-8''secret.txt");
    }

    @Test
    void headOnEncryptedShareDownload_withoutKey_redirectsToSharePage() throws Exception {
        ensureAdminPasswordSet();
        StoredFile file = createFile("secret.txt", "hello".getBytes(), "filepw");
        UploadShareLink token = createEncryptedShareToken(file);

        MockHttpServletResponse response = perform(head("/api/file/download/" + token.code));

        assertEquals(302, response.getStatus());
        assertEquals("/share/" + token.code, response.getRedirectedUrl());
        assertNull(response.getHeader("Content-Disposition"));
        assertEquals(1, remainingUses(token));
    }

    @Test
    void headOnRedirectWithoutInterstitial_doesNotSpendAUse() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = createSingleUseRedirect("https://example.com/direct");
        long visits = activityLogRepository.countByEventType(EventType.SHORTLINK_VISIT);

        // Admin sessions are redirected straight to the destination.
        MockHttpServletResponse response = perform(head("/s/" + link.code).session(adminSession()));

        assertEquals(302, response.getStatus());
        assertEquals("https://example.com/direct", response.getRedirectedUrl());
        assertUnused(link);
        assertEquals(visits, activityLogRepository.countByEventType(EventType.SHORTLINK_VISIT));
    }

    @Test
    void headOnRedirectConfirmation_doesNotSpendAUse() throws Exception {
        ensureAdminPasswordSet();
        RedirectLink link = createSingleUseRedirect("https://example.com/confirmed");
        long visits = activityLogRepository.countByEventType(EventType.SHORTLINK_VISIT);

        MockHttpServletResponse response = perform(head("/s/" + link.code + "/go"));

        assertEquals(302, response.getStatus());
        assertEquals("/s/" + link.code, response.getRedirectedUrl());
        assertUnused(link);
        assertEquals(visits, activityLogRepository.countByEventType(EventType.SHORTLINK_VISIT));

        assertEquals("https://example.com/confirmed",
                perform(post("/s/" + link.code + "/go").with(csrf())).getRedirectedUrl());
    }

    @Test
    void headOnPastePage_doesNotLogAView() throws Exception {
        ensureAdminPasswordSet();
        Paste paste = createPaste("note.txt", "hello", null, false, false);

        assertEquals(200, perform(head("/file/" + paste.uuid)).getStatus());

        assertEquals(0, activityLogRepository.countByFileAndType(paste.uuid, EventType.PASTE_VIEW));
    }

    /** Performs the request, following through to the async dispatch when the body is streamed. */
    private MockHttpServletResponse perform(RequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result.getAsyncResult();
            result = mockMvc.perform(asyncDispatch(result)).andReturn();
        }
        return result.getResponse();
    }

    private static void assertFilename(MockHttpServletResponse response, String type, String name, String encoded) {
        String header = response.getHeader("Content-Disposition");
        ContentDisposition disposition = ContentDisposition.parse(header);
        assertEquals(type, disposition.getType(), header);
        assertEquals(name, disposition.getFilename(), header);
        assertTrue(header.contains(encoded), header);
    }

    private UploadShareLink createEncryptedShareToken(StoredFile file) throws IOException {
        UploadShareLink token = createShareToken(file, null, 1);
        token.shareKeyHash = passwordEncoder.encode("share-key");
        Files.write(storageDir.resolve(file.uuid + "-share-" + token.code), new byte[]{1, 2, 3});
        return shareTokenRepository.save(token);
    }

    private RedirectLink createSingleUseRedirect(String url) {
        return shortLinkService.createRedirectLink(url, null, 1, null, false, "127.0.0.1");
    }

    private int remainingUses(ShortLink link) {
        return shareTokenRepository.findById(link.getId()).orElseThrow().remainingUses;
    }

    private void assertUnused(ShortLink link) {
        ShortLink stored = shareTokenRepository.findById(link.getId()).orElseThrow();
        assertEquals(1, stored.remainingUses);
        assertEquals(0, stored.useCount);
    }
}
