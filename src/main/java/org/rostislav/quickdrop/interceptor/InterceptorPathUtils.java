package org.rostislav.quickdrop.interceptor;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;

/**
 * Resolves the canonical path Spring MVC matched for a request, avoiding raw
 * {@link HttpServletRequest#getRequestURI()} comparisons that disagree with Spring's
 * percent-decoded {@code PathPattern} matching.
 */
final class InterceptorPathUtils {

    private InterceptorPathUtils() {
    }

    /**
     * Returns the matched controller pattern when available and specific (not {@code "/**"}),
     * otherwise falls back to the percent-decoded application path.
     */
    static String resolveMatchedPatternOrPath(HttpServletRequest request) {
        Object bestPattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (bestPattern != null) {
            String pattern = bestPattern.toString();
            if (!pattern.isEmpty() && !"/**".equals(pattern)) {
                return pattern;
            }
        }
        return resolveDecodedPath(request);
    }

    /**
     * Returns the percent-decoded request path within the application.
     */
    static String resolveDecodedPath(HttpServletRequest request) {
        if (ServletRequestPathUtils.hasParsedRequestPath(request)) {
            RequestPath requestPath = ServletRequestPathUtils.getParsedRequestPath(request);
            StringBuilder decoded = new StringBuilder();
            for (PathContainer.Element element : requestPath.pathWithinApplication().elements()) {
                if (element instanceof PathContainer.PathSegment segment) {
                    decoded.append(segment.valueToMatch());
                } else {
                    decoded.append(element.value());
                }
            }
            return decoded.toString();
        }
        String servletPath = request.getServletPath();
        if (servletPath != null && !servletPath.isEmpty()) {
            String pathInfo = request.getPathInfo();
            return pathInfo != null ? servletPath + pathInfo : servletPath;
        }
        String rawUri = request.getRequestURI();
        if (rawUri == null) {
            return "";
        }
        try {
            return UriUtils.decode(rawUri, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return rawUri;
        }
    }
}
