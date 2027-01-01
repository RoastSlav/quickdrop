package org.rostislav.quickdrop.controller;

import org.junit.jupiter.api.Test;
import org.rostislav.quickdrop.entity.Paste;
import org.rostislav.quickdrop.service.ApplicationSettingsService;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PasteConcurrentEditTest extends ControllerTestSupport {

    @MockitoSpyBean
    private ApplicationSettingsService settingsSpy;

    @Test
    void ofTwoOverlappingSavesOnlyOneSucceeds() throws Exception {
        Paste paste = createPaste("note.txt", "original", null, false, false);
        MockHttpSession session = adminSession();

        // Holds the first save after it has loaded the paste and before it stores anything.
        CountDownLatch firstIsHeld = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean hold = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (hold.compareAndSet(true, false)) {
                firstIsHeld.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).when(settingsSpy).getMaxFileSize();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> slow = pool.submit(() -> save(session, paste.uuid, "slow edit", false));
            assertTrue(firstIsHeld.await(10, TimeUnit.SECONDS));
            Future<String> locking = pool.submit(() -> save(session, paste.uuid, "locking edit", true));
            try {
                locking.get(3, TimeUnit.SECONDS);
            } catch (TimeoutException waitingForTheFirstSave) {
                // either ordering is fine; only one of the two may win
            }
            release.countDown();

            boolean slowSaved = ("/file/" + paste.uuid).equals(slow.get(10, TimeUnit.SECONDS));
            boolean lockingSaved = ("/file/" + paste.uuid).equals(locking.get(10, TimeUnit.SECONDS));

            assertNotEquals(slowSaved, lockingSaved, "exactly one of two saves from the same version may succeed");
            Paste stored = pasteRepository.findByUUID(paste.uuid).orElseThrow();
            assertEquals(lockingSaved, stored.immutable);
            assertEquals(lockingSaved ? "locking edit" : "slow edit",
                    Files.readString(storageDir.resolve(paste.uuid)));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private String save(MockHttpSession session, String uuid, String text, boolean immutable) throws Exception {
        return mockMvc.perform(post("/file/paste/edit/" + uuid).with(csrf()).session(session)
                        .param("title", "note")
                        .param("content", text)
                        .param("syntax", "text")
                        .param("immutable", String.valueOf(immutable))
                        .param("version", "0"))
                .andReturn().getResponse().getRedirectedUrl();
    }
}
