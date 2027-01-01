package org.rostislav.quickdrop.util;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses client addresses without ever resolving a host name. */
public final class ClientAddresses {

    private static final int MAX_LITERAL_LENGTH = 45;
    private static final int MAX_WITH_PORT_LENGTH = MAX_LITERAL_LENGTH + "[]:65535".length();

    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(\\." + OCTET + "){3}");
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9a-fA-F.]*:[0-9a-fA-F:.]*");
    private static final Pattern IPV4_WITH_PORT = Pattern.compile("([0-9.]+):\\d{1,5}");
    private static final Pattern BRACKETED = Pattern.compile("\\[([^]]*:[^]]*)](:\\d{1,5})?");

    private ClientAddresses() {
    }

    /**
     * Returns the IP address in a forwarding-header value, without any port or brackets, or
     * {@code null} if the value is not an address.
     */
    public static String parse(String value) {
        if (value == null) {
            return null;
        }
        String address = value.trim();
        if (address.length() > MAX_WITH_PORT_LENGTH) {
            return null;
        }
        Matcher withPort = BRACKETED.matcher(address);
        if (!withPort.matches()) {
            withPort = IPV4_WITH_PORT.matcher(address);
        }
        if (withPort.matches()) {
            address = withPort.group(1);
        }
        return IPV4.matcher(address).matches() || toIpv6Literal(address) != null ? address : null;
    }

    /**
     * Returns the key a client is rate limited under. A single IPv6 host normally controls a
     * whole /64, so IPv6 addresses are grouped by that prefix.
     */
    public static String rateLimitKey(String address) {
        int zone = address.indexOf('%');
        InetAddress parsed = toIpv6Literal(zone < 0 ? address : address.substring(0, zone));
        if (parsed == null) {
            return address;
        }
        if (!(parsed instanceof Inet6Address)) {
            return parsed.getHostAddress();
        }
        byte[] prefix = Arrays.copyOf(Arrays.copyOf(parsed.getAddress(), 8), 16);
        try {
            return InetAddress.getByAddress(prefix).getHostAddress() + "/64";
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /** IPv4-mapped literals come back as IPv4 addresses. */
    private static InetAddress toIpv6Literal(String address) {
        if (address.length() > MAX_LITERAL_LENGTH || !IPV6_CHARACTERS.matcher(address).matches()) {
            return null;
        }
        try {
            // Brackets make the JDK reject a malformed literal instead of looking it up.
            return InetAddress.getByName("[" + address + "]");
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
