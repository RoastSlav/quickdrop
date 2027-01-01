package org.rostislav.quickdrop.util;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;

import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Cases published in Google's Safe Browsing "URLs and Hashing" documentation. */
class SafeBrowsingUrlTest {

    static Stream<Arguments> canonicalizationExamples() {
        return Stream.of(
                arguments("http://host/%25%32%35", "http://host/%25"),
                arguments("http://host/%25%32%35%25%32%35", "http://host/%25%25"),
                arguments("http://host/%2525252525252525", "http://host/%25"),
                arguments("http://host/asdf%25%32%35asd", "http://host/asdf%25asd"),
                arguments("http://host/%%%25%32%35asd%%", "http://host/%25%25%25asd%25%25"),
                arguments("http://www.google.com/", "http://www.google.com/"),
                arguments("http://%31%36%38%2e%31%38%38%2e%39%39%2e%32%36/%2E%73%65%63%75%72%65/%77%77%77%2E%65%62%61%79%2E%63%6F%6D/",
                        "http://168.188.99.26/.secure/www.ebay.com/"),
                arguments("http://195.127.0.11/uploads/%20%20%20%20/.verify/.eBaysecure=updateuserdataxplimnbqmn-xplmvalidateinfoswqpcmlx=hgplmcx/",
                        "http://195.127.0.11/uploads/%20%20%20%20/.verify/.eBaysecure=updateuserdataxplimnbqmn-xplmvalidateinfoswqpcmlx=hgplmcx/"),
                arguments("http://host%23.com/%257Ea%2521b%2540c%2523d%2524e%25f%255E00%252611%252A22%252833%252944_55%252B",
                        "http://host%23.com/~a!b@c%23d$e%25f^00&11*22(33)44_55+"),
                arguments("http://3279880203/blah", "http://195.127.0.11/blah"),
                arguments("http://www.google.com/blah/..", "http://www.google.com/"),
                arguments("www.google.com/", "http://www.google.com/"),
                arguments("www.google.com", "http://www.google.com/"),
                arguments("http://www.evil.com/blah#frag", "http://www.evil.com/blah"),
                arguments("http://www.GOOgle.com/", "http://www.google.com/"),
                arguments("http://www.google.com.../", "http://www.google.com/"),
                arguments("http://www.google.com/foo\tbar\rbaz\n2", "http://www.google.com/foobarbaz2"),
                arguments("http://www.google.com/q?", "http://www.google.com/q?"),
                arguments("http://www.google.com/q?r?", "http://www.google.com/q?r?"),
                arguments("http://www.google.com/q?r?s", "http://www.google.com/q?r?s"),
                arguments("http://evil.com/foo#bar#baz", "http://evil.com/foo"),
                arguments("http://evil.com/foo;", "http://evil.com/foo;"),
                arguments("http://evil.com/foo?bar;", "http://evil.com/foo?bar;"),
                // The documented input holds the raw bytes 0x01 0x80; 0x80 alone is written escaped here.
                arguments("http://\u0001%80.com/", "http://%01%80.com/"),
                arguments("http://notrailingslash.com", "http://notrailingslash.com/"),
                arguments("http://www.gotaport.com:1234/", "http://www.gotaport.com/"),
                arguments("  http://www.google.com/  ", "http://www.google.com/"),
                arguments("http:// leadingspace.com/", "http://%20leadingspace.com/"),
                arguments("http://%20leadingspace.com/", "http://%20leadingspace.com/"),
                arguments("%20leadingspace.com/", "http://%20leadingspace.com/"),
                arguments("https://www.securesite.com/", "https://www.securesite.com/"),
                arguments("http://host.com/ab%23cd", "http://host.com/ab%23cd"),
                arguments("http://host.com//twoslashes?more//slashes", "http://host.com/twoslashes?more//slashes"),
                arguments("http://[2001:0db8:0000::1]/", "http://[2001:db8::1]/"),
                arguments("http://[::ffff:1.2.3.4]/", "http://1.2.3.4/"),
                arguments("http://[64:ff9b::1.2.3.4]/", "http://1.2.3.4/"),
                arguments("http://0x7f.1/", "http://127.0.0.1/"),
                arguments("http://0177.0.0.01/", "http://127.0.0.1/"),
                arguments("http://user:pw@b\u00fccher.example:80/", "http://xn--bcher-kva.example/")
        );
    }

    @ParameterizedTest
    @MethodSource("canonicalizationExamples")
    void canonicalizes(String input, String expected) {
        assertEquals(expected, SafeBrowsingUrl.canonicalize(input).toString());
    }

    static Stream<Arguments> expressionExamples() {
        return Stream.of(
                arguments("http://a.b.com/1/2.html?param=1", Set.of(
                        "a.b.com/1/2.html?param=1", "a.b.com/1/2.html", "a.b.com/", "a.b.com/1/",
                        "b.com/1/2.html?param=1", "b.com/1/2.html", "b.com/", "b.com/1/")),
                arguments("http://a.b.c.d.e.f.com/1.html", Set.of(
                        "a.b.c.d.e.f.com/1.html", "a.b.c.d.e.f.com/", "c.d.e.f.com/1.html", "c.d.e.f.com/",
                        "d.e.f.com/1.html", "d.e.f.com/", "e.f.com/1.html", "e.f.com/", "f.com/1.html", "f.com/")),
                arguments("http://1.2.3.4/1/", Set.of("1.2.3.4/1/", "1.2.3.4/")),
                // The public suffix "co.uk" is probed as well; see SafeBrowsingUrl#expressions.
                arguments("http://example.co.uk/1", Set.of("example.co.uk/1", "example.co.uk/", "co.uk/1", "co.uk/")),
                arguments("http://b.com/1/2/3/4/5.html", Set.of(
                        "b.com/1/2/3/4/5.html", "b.com/", "b.com/1/", "b.com/1/2/", "b.com/1/2/3/"))
        );
    }

    @ParameterizedTest
    @MethodSource("expressionExamples")
    void buildsHostSuffixPathPrefixExpressions(String url, Set<String> expected) {
        var expressions = SafeBrowsingUrl.canonicalize(url).expressions();
        assertEquals(expected, Set.copyOf(expressions));
        assertEquals(expected.size(), expressions.size());
    }
}
