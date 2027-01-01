package org.rostislav.quickdrop.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * User-written markdown reaches pages that run htmx and Alpine, so templates have to render
 * it through {@code js/markdown.js} into containers htmx ignores.
 */
class MarkdownTemplateTest {

    private static final Pattern DIRECT_LIBRARY_USE =
            Pattern.compile("DOMPurify\\s*\\.\\s*sanitize|\\bmarked\\w*\\s*\\.\\s*parse|\\.markdown\\s*\\(");

    @Test
    void templatesRenderMarkdownOnlyThroughTheSharedHelper() throws IOException {
        for (Resource template : new PathMatchingResourcePatternResolver()
                .getResources("classpath:/templates/**/*.html")) {
            String html = template.getContentAsString(StandardCharsets.UTF_8);
            assertFalse(DIRECT_LIBRARY_USE.matcher(html).find(), template.getFilename());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "pasteView.html, id=\"markdownPasteContent\"",
            "pastebin.html, class=\"editor-wrapper"
    })
    void markdownContainersDisableHtmx(String template, String marker) throws IOException {
        String html = new PathMatchingResourcePatternResolver()
                .getResource("classpath:/templates/" + template)
                .getContentAsString(StandardCharsets.UTF_8);

        int position = html.indexOf(marker);
        assertTrue(position >= 0, marker);
        String tag = html.substring(html.lastIndexOf('<', position), html.indexOf('>', position));
        assertTrue(tag.contains("hx-disable"), tag);
    }
}
