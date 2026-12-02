package org.rostislav.quickdrop.support;

import org.rostislav.quickdrop.service.UrlSafetyValidator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Resolves RFC 2606 example domains ({@code example.com}, {@code example.org},
 * {@code example.net} and their subdomains) to a fixed public IPv4 literal in the
 * {@code test} profile so Spring integration tests never flake on transient upstream
 * DNS failures while still running the real safety checks for private/loopback/invalid hosts.
 */
@Configuration
@Profile("test")
public class TestDnsConfig {

    private static final byte[] EXAMPLE_PUBLIC_IPV4 = new byte[]{(byte) 93, (byte) 184, (byte) 216, 34};

    @Bean
    @Primary
    public UrlSafetyValidator testUrlSafetyValidator() {
        return new UrlSafetyValidator() {
            @Override
            protected InetAddress[] resolveHost(String host) throws UnknownHostException {
                if (isExampleDomain(host)) {
                    return new InetAddress[]{InetAddress.getByAddress(host, EXAMPLE_PUBLIC_IPV4)};
                }
                return super.resolveHost(host);
            }
        };
    }

    public static boolean isExampleDomain(String host) {
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.equals("example.com") || lower.endsWith(".example.com")
                || lower.equals("example.org") || lower.endsWith(".example.org")
                || lower.equals("example.net") || lower.endsWith(".example.net");
    }
}
