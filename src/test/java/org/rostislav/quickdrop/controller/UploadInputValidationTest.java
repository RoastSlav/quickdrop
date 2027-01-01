package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Upload;
import org.rostislav.quickdrop.service.AsyncFileMergeService;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Input limits of {@code POST /api/file/upload-chunk}. */
class UploadInputValidationTest extends ControllerTestSupport {

    private static MockMultipartHttpServletRequestBuilder chunk(String uploadId, int chunkNumber, int totalChunks, byte[] bytes) {
        return (MockMultipartHttpServletRequestBuilder) multipart("/api/file/upload-chunk")
                .file(new MockMultipartFile("file", "data.bin", "application/octet-stream", bytes))
                .with(csrf())
                .param("chunkNumber", String.valueOf(chunkNumber))
                .param("totalChunks", String.valueOf(totalChunks))
                .param("uploadId", uploadId);
    }

    private static MockMultipartHttpServletRequestBuilder singleChunk(String uploadId) {
        return chunk(uploadId, 0, 1, new byte[1000]);
    }

    private Upload completedUpload(String uploadId) throws InterruptedException {
        AsyncFileMergeService.UploadProgress progress = waitForUploadCompletion(uploadId);
        assertEquals("complete", progress.status(), progress.error());
        return fileRepository.findByUUID(progress.uuid()).orElseThrow();
    }

    private ResultActions expectRejected(MockMultipartHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());
    }

    @Test
    void uploadWithoutFileSizeStoresTheReceivedSize() throws Exception {
        ensureAdminPasswordSet();
        String uploadId = UUID.randomUUID().toString();

        mockMvc.perform(singleChunk(uploadId).param("fileName", "data.bin"))
                .andExpect(status().isAccepted());

        assertEquals(1000, completedUpload(uploadId).size);
    }

    @Test
    void understatedFileSizeDoesNotChangeTheStoredSize() throws Exception {
        ensureAdminPasswordSet();
        String uploadId = UUID.randomUUID().toString();

        mockMvc.perform(chunk(uploadId, 0, 2, new byte[600]).param("fileName", "data.bin").param("fileSize", "1"))
                .andExpect(status().isOk());
        mockMvc.perform(chunk(uploadId, 1, 2, new byte[400]).param("fileName", "data.bin").param("fileSize", "1"))
                .andExpect(status().isAccepted());

        assertEquals(1000, completedUpload(uploadId).size);
    }

    @Test
    void metadataAtTheLengthLimitsIsAccepted() throws Exception {
        ensureAdminPasswordSet();
        String uploadId = UUID.randomUUID().toString();

        mockMvc.perform(singleChunk(uploadId)
                        .param("fileName", "f".repeat(512))
                        .param("description", "d".repeat(1000))
                        .param("archiveName", "a".repeat(512))
                        .param("password", "p".repeat(72)))
                .andExpect(status().isAccepted());

        assertEquals(1000, completedUpload(uploadId).description.length());
    }

    @Test
    void overlongDescriptionIsRejected() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(singleChunk(UUID.randomUUID().toString())
                .param("fileName", "data.bin")
                .param("description", "d".repeat(1001)));
    }

    @Test
    void overlongFileNameIsRejected() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(singleChunk(UUID.randomUUID().toString()).param("fileName", "f".repeat(513)));
    }

    @Test
    void overlongArchiveNameIsRejected() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(singleChunk(UUID.randomUUID().toString())
                .param("fileName", "data.zip")
                .param("archiveName", "a".repeat(513)));
    }

    @Test
    void passwordOver72BytesIsRejectedAtTheFirstChunk() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(chunk(UUID.randomUUID().toString(), 0, 3, new byte[10])
                .param("fileName", "data.bin")
                .param("password", "p".repeat(73)));
    }

    @Test
    void passwordLimitCountsBytesNotCharacters() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(chunk(UUID.randomUUID().toString(), 0, 3, new byte[10])
                .param("fileName", "data.bin")
                .param("password", "é".repeat(37)));
    }

    @Test
    void blankPasswordIsNotHeldForAPendingUpload() throws Exception {
        ensureAdminPasswordSet();
        String uploadId = UUID.randomUUID().toString();
        try {
            mockMvc.perform(chunk(uploadId, 0, 2, new byte[10])
                            .param("fileName", "data.bin")
                            .param("password", " ".repeat(100_000)))
                    .andExpect(status().isOk());

            Map<?, ?> tasks = (Map<?, ?>) ReflectionTestUtils.getField(asyncFileMergeService, "mergeTasks");
            Object request = ReflectionTestUtils.getField(tasks.get(uploadId), "request");
            assertNull(ReflectionTestUtils.getField(request, "password"));
        } finally {
            asyncFileMergeService.abortUpload(uploadId);
        }
    }

    @Test
    void tooManyChunksIsABadRequest() throws Exception {
        ensureAdminPasswordSet();
        expectRejected(chunk(UUID.randomUUID().toString(), 0, 10_001, new byte[10]).param("fileName", "data.bin"));
    }
}
