package org.rostislav.quickdrop.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.filter.FormContentFilter;

import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class FormContentBodyTest {

    @Autowired
    private ApplicationContext context;

    /** The filter copies a whole PUT, PATCH or DELETE form body into memory, with no size limit. */
    @Test
    void formBodiesOfPutPatchAndDeleteAreNotBuffered() {
        assertTrue(context.getBeansOfType(FormContentFilter.class).isEmpty());
    }
}
