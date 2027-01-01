package org.rostislav.quickdrop.util;

import java.net.IDN;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A URL in the canonical form Google Safe Browsing hashes, as specified in
 * <a href="https://developers.google.com/safe-browsing/reference/URLs.and.Hashing">URLs and Hashing</a>.
 *
 * @param query without the {@code ?}, or {@code null} if the URL has none
 */
public record SafeBrowsingUrl(String scheme, String host, String path, String query) {
    private static final Pattern SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*)://");
    private static final Pattern PORT = Pattern.compile(":[0-9]*$");
    private static final Pattern IPV4_PART = Pattern.compile("0x[0-9a-f]+|[0-9]+");
    private static final Pattern DOTTED_QUAD = Pattern.compile("([0-9]+\\.){3}[0-9]+");
    private static final int MAX_HOST_LABELS = 5;
    private static final int MAX_PATH_PREFIXES = 4;

    public static SafeBrowsingUrl canonicalize(String url) {
        String rest = url.replace("\t", "").replace("\r", "").replace("\n", "").strip();
        int fragment = rest.indexOf('#');
        if (fragment >= 0) {
            rest = rest.substring(0, fragment);
        }

        String scheme = "http";
        Matcher schemeMatcher = SCHEME.matcher(rest);
        if (schemeMatcher.find()) {
            scheme = schemeMatcher.group(1).toLowerCase(Locale.ROOT);
            rest = rest.substring(schemeMatcher.end());
        }

        int authorityEnd = 0;
        while (authorityEnd < rest.length() && rest.charAt(authorityEnd) != '/' && rest.charAt(authorityEnd) != '?') {
            authorityEnd++;
        }
        String authority = rest.substring(0, authorityEnd);
        authority = PORT.matcher(authority.substring(authority.lastIndexOf('@') + 1)).replaceFirst("");

        // From here each char stands for one byte, since unescaping can produce invalid UTF-8.
        String remainder = unescapeFully(rest.substring(authorityEnd));
        int queryStart = remainder.indexOf('?');
        String path = queryStart < 0 ? remainder : remainder.substring(0, queryStart);
        String query = queryStart < 0 ? null : escape(remainder.substring(queryStart + 1));

        return new SafeBrowsingUrl(scheme, escape(canonicalHost(unescapeFully(authority))),
                escape(UrlCanonicalizer.resolvePath(path, true)), query);
    }

    /**
     * The host-suffix/path-prefix expressions to hash. Host suffixes come from the last five labels
     * without consulting the Public Suffix List, so under a suffix such as {@code co.uk} the suffix
     * itself is included too.
     */
    public List<String> expressions() {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add(host);
        if (!host.startsWith("[") && !DOTTED_QUAD.matcher(host).matches()) {
            String[] labels = host.split("\\.");
            for (int count = Math.min(labels.length, MAX_HOST_LABELS); count >= 2; count--) {
                hosts.add(String.join(".", Arrays.copyOfRange(labels, labels.length - count, labels.length)));
            }
        }

        Set<String> paths = new LinkedHashSet<>();
        if (query != null) {
            paths.add(path + "?" + query);
        }
        paths.add(path);
        String[] segments = path.split("/");
        StringBuilder prefix = new StringBuilder("/");
        paths.add("/");
        for (int i = 1; i < Math.min(segments.length - 1, MAX_PATH_PREFIXES); i++) {
            paths.add(prefix.append(segments[i]).append('/').toString());
        }

        List<String> expressions = new ArrayList<>();
        for (String h : hosts) {
            for (String p : paths) {
                expressions.add(h + p);
            }
        }
        return expressions;
    }

    @Override
    public String toString() {
        return scheme + "://" + host + path + (query == null ? "" : "?" + query);
    }

    private static String unescapeFully(String value) {
        String current = new String(value.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        while (true) {
            StringBuilder next = new StringBuilder(current.length());
            for (int i = 0; i < current.length(); i++) {
                char c = current.charAt(i);
                if (c == '%' && i + 2 < current.length()) {
                    int high = Character.digit(current.charAt(i + 1), 16);
                    int low = Character.digit(current.charAt(i + 2), 16);
                    if (high >= 0 && low >= 0) {
                        next.append((char) (high * 16 + low));
                        i += 2;
                        continue;
                    }
                }
                next.append(c);
            }
            if (next.length() == current.length()) {
                return current;
            }
            current = next.toString();
        }
    }

    private static String escape(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 32 || c >= 127 || c == '#' || c == '%') {
                result.append('%').append(String.format("%02X", (int) c));
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static String canonicalHost(String bytes) {
        String host = asciiLowercase(UrlCanonicalizer.trimDots(toPunycode(bytes)));
        if (host.startsWith("[") && host.endsWith("]") && host.contains(":")) {
            return canonicalIpv6(host);
        }
        String ipv4 = parseIpv4(host);
        return ipv4 != null ? ipv4 : host;
    }

    private static String toPunycode(String bytes) {
        if (bytes.chars().allMatch(c -> c < 128)) {
            return bytes;
        }
        try {
            String decoded = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(bytes.getBytes(StandardCharsets.ISO_8859_1)))
                    .toString();
            return IDN.toASCII(decoded, IDN.ALLOW_UNASSIGNED);
        } catch (CharacterCodingException | IllegalArgumentException e) {
            return bytes;
        }
    }

    private static String asciiLowercase(String value) {
        StringBuilder result = new StringBuilder(value);
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                result.setCharAt(i, (char) (c + ('a' - 'A')));
            }
        }
        return result.toString();
    }

    /** Reads the decimal, octal, hex and shortened IPv4 spellings; {@code null} if it is not one. */
    private static String parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length > 4) {
            return null;
        }
        long address = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (!IPV4_PART.matcher(part).matches()) {
                return null;
            }
            long value;
            try {
                value = part.startsWith("0x") ? Long.parseLong(part.substring(2), 16)
                        : Long.parseLong(part, part.startsWith("0") ? 8 : 10);
            } catch (NumberFormatException e) {
                return null;
            }
            // The last part fills all the bytes the earlier ones left over.
            int width = i == parts.length - 1 ? 4 - i : 1;
            if (value >= 1L << (8 * width)) {
                return null;
            }
            address = (address << (8 * width)) | value;
        }
        return dotted(address);
    }

    private static String dotted(long address) {
        return (address >> 24 & 0xff) + "." + (address >> 16 & 0xff) + "." + (address >> 8 & 0xff) + "." + (address & 0xff);
    }

    private static String canonicalIpv6(String host) {
        InetAddress address;
        try {
            // A bracketed literal is parsed in place and never looked up in DNS.
            address = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            return host;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address || isNat64(bytes)) {
            return dotted(Integer.toUnsignedLong(ByteBuffer.wrap(bytes, bytes.length - 4, 4).getInt()));
        }

        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = (bytes[2 * i] & 0xff) << 8 | (bytes[2 * i + 1] & 0xff);
        }
        // "::" replaces the longest run of two or more zero groups (RFC 5952).
        int runStart = -1;
        int runLength = 1;
        for (int i = 0; i < 8; i++) {
            int end = i;
            while (end < 8 && groups[end] == 0) {
                end++;
            }
            if (end - i > runLength) {
                runStart = i;
                runLength = end - i;
            }
        }
        StringBuilder result = new StringBuilder("[");
        for (int i = 0; i < 8; i++) {
            if (i == runStart) {
                result.append("::");
                i += runLength - 1;
                continue;
            }
            if (result.length() > 1 && result.charAt(result.length() - 1) != ':') {
                result.append(':');
            }
            result.append(Integer.toHexString(groups[i]));
        }
        return result.append(']').toString();
    }

    /** The NAT64 well-known prefix {@code 64:ff9b::/96}. */
    private static boolean isNat64(byte[] bytes) {
        return bytes.length == 16
                && Arrays.equals(bytes, 0, 12, new byte[]{0, 0x64, (byte) 0xff, (byte) 0x9b, 0, 0, 0, 0, 0, 0, 0, 0}, 0, 12);
    }
}
