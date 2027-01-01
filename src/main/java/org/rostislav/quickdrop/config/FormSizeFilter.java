package org.rostislav.quickdrop.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Gives the paste create and edit forms a larger size limit than Tomcat's 2 MB default,
 * which stays in force for every other request. Tomcat's limit is per connector, so the
 * body of these two forms is read and parsed here instead. Oversized multipart text
 * fields, which Tomcat reports as a server error, are answered with 413.
 *
 * <p>Runs ahead of every filter that reads parameters, including CSRF protection.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class FormSizeFilter extends OncePerRequestFilter {
    // URL encoding triples non-ASCII text, so 10 MB of paste content needs up to 30 MB.
    static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final int MAX_FIELDS = 100;
    private static final Pattern PASTE_FORM_PATH = Pattern.compile("/file/paste(/edit/[^/]+)?");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (isPasteForm(request)) {
            filterPasteForm(request, response, filterChain);
            return;
        }
        try {
            filterChain.doFilter(request, response);
        } catch (ServletException | IllegalStateException e) {
            if (response.isCommitted() || !exceedsPostSize(e)) {
                throw e;
            }
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        }
    }

    private static boolean isPasteForm(HttpServletRequest request) {
        String contentType = request.getContentType();
        return "POST".equals(request.getMethod())
                && contentType != null
                && contentType.toLowerCase(Locale.ROOT).startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                && PASTE_FORM_PATH.matcher(UrlPathHelper.defaultInstance.getPathWithinApplication(request)).matches();
    }

    private static boolean exceedsPostSize(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof IllegalStateException && String.valueOf(cause.getMessage()).contains("maxPostSize")) {
                return true;
            }
        }
        return false;
    }

    private void filterPasteForm(HttpServletRequest request,
                                 HttpServletResponse response,
                                 FilterChain filterChain) throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        // Bounded read: a chunked request declares no length.
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }

        Map<String, List<String>> fields = new LinkedHashMap<>();
        // With the body consumed, the container reports the query string parameters only.
        request.getParameterMap().forEach((name, values) ->
                fields.computeIfAbsent(name, key -> new ArrayList<>()).addAll(Arrays.asList(values)));
        try {
            parseInto(fields, new String(body, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }

        filterChain.doFilter(new FormRequest(request, fields), response);
    }

    private static void parseInto(Map<String, List<String>> fields, String body) {
        int count = 0;
        int start = 0;
        while (start < body.length()) {
            int end = body.indexOf('&', start);
            if (end < 0) {
                end = body.length();
            }
            if (end > start) {
                if (++count > MAX_FIELDS) {
                    throw new IllegalArgumentException("Too many form fields");
                }
                String pair = body.substring(start, end);
                int equals = pair.indexOf('=');
                String name = equals < 0 ? pair : pair.substring(0, equals);
                String value = equals < 0 ? "" : pair.substring(equals + 1);
                fields.computeIfAbsent(URLDecoder.decode(name, StandardCharsets.UTF_8), key -> new ArrayList<>())
                        .add(URLDecoder.decode(value, StandardCharsets.UTF_8));
            }
            start = end + 1;
        }
    }

    private static final class FormRequest extends HttpServletRequestWrapper {
        private final Map<String, String[]> parameters = new LinkedHashMap<>();

        private FormRequest(HttpServletRequest request, Map<String, List<String>> fields) {
            super(request);
            fields.forEach((name, values) -> parameters.put(name, values.toArray(String[]::new)));
        }

        @Override
        public String getParameter(String name) {
            String[] values = parameters.get(name);
            return values == null ? null : values[0];
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            return Collections.unmodifiableMap(parameters);
        }

        @Override
        public Enumeration<String> getParameterNames() {
            return Collections.enumeration(parameters.keySet());
        }

        @Override
        public String[] getParameterValues(String name) {
            String[] values = parameters.get(name);
            return values == null ? null : values.clone();
        }
    }
}
