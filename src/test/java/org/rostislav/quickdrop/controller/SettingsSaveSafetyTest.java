package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.rostislav.quickdrop.entity.ApplicationSettingsEntity;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * A settings save must not lose stored secrets, persist a value that breaks the app, or
 * report success for something it did not save.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SettingsSaveSafetyTest extends ControllerTestSupport {

    private static final List<String> SECRETS = List.of(
            "stored-smtp-secret", "stored-s3-secret", "stored-azure-connection", "stored-sftp-secret",
            "stored-sftp-private-key", "stored-webdav-secret", "stored-urlhaus-key", "stored-safe-browsing-key");

    @BeforeEach
    void storeSecrets() {
        updateSettings(s -> {
            s.setSmtpPassword("stored-smtp-secret");
            s.setS3SecretKey("stored-s3-secret");
            s.setAzureConnectionString("stored-azure-connection");
            s.setSftpPassword("stored-sftp-secret");
            s.setSftpPrivateKey("stored-sftp-private-key");
            s.setWebDavPassword("stored-webdav-secret");
            s.setUrlhausAuthKey("stored-urlhaus-key");
            s.setSafeBrowsingApiKey("stored-safe-browsing-key");
            s.setAppName("Before");
        });
    }

    private Map<String, String> form() {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("maxFileSize", "1024");
        form.put("maxFileLifeTime", "30");
        form.put("fileStoragePath", storageDir.toString());
        form.put("fileDeletionCron", "0 0 2 * * *");
        form.put("reputationFeedCron", "0 0 4 * * *");
        form.put("activityRetentionCron", "0 30 3 * * *");
        form.put("backupCron", "0 0 4 * * *");
        form.put("maxBackups", "7");
        form.put("sessionLifeTime", "30");
        form.put("appName", "After");
        for (String secret : List.of("smtpPassword", "s3SecretKey", "azureConnectionString", "sftpPassword",
                "sftpPrivateKey", "webDavPassword", "urlhausAuthKey", "safeBrowsingApiKey")) {
            form.put(secret, "");
        }
        return form;
    }

    private <B extends AbstractMockHttpServletRequestBuilder<B>> B submit(B request, Map<String, String> form) {
        form.forEach(request::param);
        return request.session(adminSession()).with(csrf());
    }

    private ApplicationSettingsEntity stored() {
        return applicationSettingsRepository.findById(1L).orElseThrow();
    }

    private static List<String> secretsOf(ApplicationSettingsEntity s) {
        return List.of(s.getSmtpPassword(), s.getS3SecretKey(), String.valueOf(s.getAzureConnectionString()),
                s.getSftpPassword(), s.getSftpPrivateKey(), s.getWebDavPassword(),
                String.valueOf(s.getUrlhausAuthKey()), String.valueOf(s.getSafeBrowsingApiKey()));
    }

    @Test
    void blankSecretFieldsKeepTheStoredSecrets() throws Exception {
        mockMvc.perform(submit(post("/admin/api/save"), form())).andExpect(status().isOk());

        assertEquals("After", stored().getAppName());
        assertEquals(SECRETS, secretsOf(stored()));
    }

    @Test
    void filledSecretFieldsReplaceTheStoredSecrets() throws Exception {
        Map<String, String> form = form();
        form.put("azureConnectionString", "new-azure");
        form.put("urlhausAuthKey", "new-urlhaus");
        form.put("safeBrowsingApiKey", "new-safe-browsing");

        mockMvc.perform(submit(post("/admin/api/save"), form)).andExpect(status().isOk());

        assertEquals("new-azure", stored().getAzureConnectionString());
        assertEquals("new-urlhaus", stored().getUrlhausAuthKey());
        assertEquals("new-safe-browsing", stored().getSafeBrowsingApiKey());
    }

    @Test
    void settingsPageDoesNotContainStoredSecrets() throws Exception {
        String html = mockMvc.perform(get("/admin/settings").session(adminSession()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        for (String secret : SECRETS) {
            assertFalse(html.contains(secret), secret + " is rendered into the settings page");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "fileDeletionCron, invalidCron",
            "reputationFeedCron, invalidCron",
            "activityRetentionCron, invalidCron",
            "backupCron, invalidBackupCron"
    })
    void invalidCronIsRejectedAndNothingIsSaved(String field, String errorCode) throws Exception {
        Map<String, String> form = form();
        form.put(field, "30 3 * * *");
        form.put("activityRetentionEnabled", "true");
        form.put("backupScheduleEnabled", "true");

        mockMvc.perform(submit(post("/admin/api/save"), form)).andExpect(status().isBadRequest());
        mockMvc.perform(submit(post("/admin/save"), form))
                .andExpect(redirectedUrl("settings?error=" + errorCode));

        assertEquals("Before", stored().getAppName());
    }

    private static List<MockMultipartFile> rejectedLogos() {
        return List.of(
                new MockMultipartFile("appLogo", "logo.png", "image/png", new byte[2 * 1024 * 1024 + 1]),
                new MockMultipartFile("appLogo", "logo.svg", "image/svg+xml",
                        "<svg></svg>".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("appLogo", ".logo.png", "image/png", new byte[]{1, 2, 3, 4, 5}));
    }

    @Test
    void rejectedLogoFailsTheSaveWithAMessage() throws Exception {
        for (MockMultipartFile logo : rejectedLogos()) {
            MockMultipartHttpServletRequestBuilder request = multipart("/admin/api/save").file(logo);

            String body = mockMvc.perform(submit(request, form()))
                    .andExpect(status().isBadRequest())
                    .andReturn().getResponse().getContentAsString();

            assertTrue(body.toLowerCase().contains("logo"), "unhelpful message: " + body);
            assertEquals("Before", stored().getAppName());
            assertNull(stored().getLogoFileName());
        }
    }

    @Test
    void rejectedLogoIsReportedOnTheSettingsPage() throws Exception {
        MockMultipartHttpServletRequestBuilder request = multipart("/admin/save").file(rejectedLogos().get(0));

        mockMvc.perform(submit(request, form())).andExpect(redirectedUrl("settings?error=invalidLogo"));

        mockMvc.perform(get("/admin/settings").param("error", "invalidLogo").session(adminSession()))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Logo not accepted")));
    }
}
