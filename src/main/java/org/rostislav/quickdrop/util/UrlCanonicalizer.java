package org.rostislav.quickdrop.util;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The single spelling of a host or URL that the domain rules and reputation feeds compare in.
 * For matching only: stored and redirected-to URLs stay as entered.
 */
public final class UrlCanonicalizer {
    private static final Pattern DOT_RUNS = Pattern.compile("\\.{2,}");
    private static final Pattern URL_PARTS = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*)://([^/?]*)([^?]*)(\\?.*)?$");
    private static final Pattern PORT = Pattern.compile(":([0-9]*)$");

    private UrlCanonicalizer() {
    }

    /** Lowercase, with no leading, trailing or repeated dots. */
    public static String host(String host) {
        return trimDots(host.toLowerCase(Locale.ROOT));
    }

    static String trimDots(String host) {
        String collapsed = host.contains("..") ? DOT_RUNS.matcher(host).replaceAll(".") : host;
        int start = collapsed.startsWith(".") ? 1 : 0;
        int end = collapsed.length() > start && collapsed.endsWith(".") ? collapsed.length() - 1 : collapsed.length();
        return collapsed.substring(start, end);
    }

    /**
     * Drops the fragment, credentials, default port and trailing slash, decodes escaped unreserved
     * characters and resolves dot segments. The result is lowercase throughout.
     */
    public static String url(String url) {
        String stripped = url.strip();
        int fragment = stripped.indexOf('#');
        if (fragment >= 0) {
            stripped = stripped.substring(0, fragment);
        }
        Matcher parts = URL_PARTS.matcher(stripped);
        if (!parts.matches()) {
            return stripped.toLowerCase(Locale.ROOT);
        }

        String scheme = parts.group(1).toLowerCase(Locale.ROOT);
        String authority = parts.group(2);
        authority = authority.substring(authority.lastIndexOf('@') + 1);
        String port = "";
        Matcher portMatcher = PORT.matcher(authority);
        if (portMatcher.find()) {
            String digits = portMatcher.group(1).replaceFirst("^0+(?=.)", "");
            boolean isDefault = digits.isEmpty()
                    || ("http".equals(scheme) && "80".equals(digits))
                    || ("https".equals(scheme) && "443".equals(digits));
            port = isDefault ? "" : ":" + digits;
            authority = authority.substring(0, portMatcher.start());
        }

        String path = resolvePath(normalizeEscapes(parts.group(3)), false);
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String query = parts.group(4) == null ? "" : normalizeEscapes(parts.group(4));

        return (scheme + "://" + host(normalizeEscapes(authority)) + port + path + query).toLowerCase(Locale.ROOT);
    }

    /** Resolves {@code .} and {@code ..} segments; the result always starts with a slash. */
    static String resolvePath(String path, boolean collapseSlashes) {
        String[] segments = path.split("/", -1);
        List<String> resolved = new ArrayList<>();
        for (int i = path.startsWith("/") ? 1 : 0; i < segments.length; i++) {
            String segment = segments[i];
            boolean dotSegment = ".".equals(segment) || "..".equals(segment);
            if ("..".equals(segment) && !resolved.isEmpty()) {
                resolved.removeLast();
            }
            boolean last = i == segments.length - 1;
            if (!dotSegment && !(collapseSlashes && segment.isEmpty() && !last)) {
                resolved.add(segment);
            } else if (dotSegment && last) {
                resolved.add("");
            }
        }
        return "/" + String.join("/", resolved);
    }

    /** Decodes escaped unreserved characters (RFC 3986) and escapes non-ASCII ones as UTF-8. */
    private static String normalizeEscapes(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder result = new StringBuilder(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            if (b == '%' && i + 2 < bytes.length) {
                int high = Character.digit(bytes[i + 1], 16);
                int low = Character.digit(bytes[i + 2], 16);
                if (high >= 0 && low >= 0 && isUnreserved(high * 16 + low)) {
                    result.append((char) (high * 16 + low));
                    i += 2;
                    continue;
                }
            }
            if (b > 127) {
                result.append('%').append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 0xf, 16));
            } else {
                result.append((char) b);
            }
        }
        return result.toString();
    }

    private static boolean isUnreserved(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '.' || c == '_' || c == '~';
    }
}
