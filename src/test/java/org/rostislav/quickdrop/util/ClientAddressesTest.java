package org.rostislav.quickdrop.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ClientAddressesTest {

    @Test
    void parseAcceptsAddressLiterals() {
        for (String address : new String[]{"0.0.0.0", "203.0.113.255", "::", "::1", "2001:db8::7",
                "2001:0db8:0000:0000:0000:0000:0000:0007", "::ffff:203.0.113.9"}) {
            assertEquals(address, ClientAddresses.parse(address));
        }
    }

    @Test
    void parseRejectsEverythingElse() {
        for (String value : new String[]{"", "localhost", "203.0.113.256", "2001:db8::g", ":::", "[203.0.113.9]",
                "2001:db8::7/64", "a:b"}) {
            assertNull(ClientAddresses.parse(value), value);
        }
        assertNull(ClientAddresses.parse(null));
    }

    @Test
    void rateLimitKeyGroupsIpv6BySlash64() {
        assertEquals("203.0.113.9", ClientAddresses.rateLimitKey("203.0.113.9"));
        assertEquals("203.0.113.9", ClientAddresses.rateLimitKey("::ffff:203.0.113.9"));
        assertEquals("2001:db8:1:2:0:0:0:0/64", ClientAddresses.rateLimitKey("2001:db8:1:2:3:4:5:6"));
        assertEquals("2001:db8:1:2:0:0:0:0/64", ClientAddresses.rateLimitKey("2001:DB8:1:2::1"));
        assertEquals("fe80:0:0:0:0:0:0:0/64", ClientAddresses.rateLimitKey("fe80::1%eth0"));
    }
}
