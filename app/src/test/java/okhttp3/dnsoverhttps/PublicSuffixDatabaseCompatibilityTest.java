package okhttp3.dnsoverhttps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import okhttp3.internal.publicsuffix.PublicSuffixDatabase;

import org.junit.Test;

/**
 * Regression fixtures for the Public Suffix List behavior used by DoH host classification.
 *
 * Keep this test independent from DNS transport, cache, and fallback tests. The same fixtures
 * must pass before and after any OkHttp upgrade; do not replace PSL matching with string heuristics.
 */
public class PublicSuffixDatabaseCompatibilityTest {

    @Test
    public void registrableDomainsAreResolvedForCommonPublicSuffixes() {
        assertEffectiveTldPlusOne("example.com", "example.com");
        assertEffectiveTldPlusOne("video.example.com", "example.com");
        assertEffectiveTldPlusOne("example.co.uk", "example.co.uk");
        assertEffectiveTldPlusOne("cdn.example.co.uk", "example.co.uk");
        assertEffectiveTldPlusOne("example.com.cn", "example.com.cn");
    }

    @Test
    public void privateSuffixRulesRemainRecognized() {
        // These are private PSL rules, not ordinary one-label public suffixes.
        assertEffectiveTldPlusOne("alice.github.io", "alice.github.io");
        assertEffectiveTldPlusOne("img.alice.github.io", "alice.github.io");
        assertEffectiveTldPlusOne("project.appspot.com", "project.appspot.com");
        assertEffectiveTldPlusOne("myblog.blogspot.com", "myblog.blogspot.com");
    }

    @Test
    public void publicSuffixesDoNotProduceARegistrableDomain() {
        assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("com"));
        assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("co.uk"));
        assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("github.io"));
        assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("appspot.com"));
    }

    @Test
    public void dohPrivateHostClassificationKeepsItsExistingMeaning() {
        assertTrue(DnsOverHttps.isPrivateHost("com"));
        assertTrue(DnsOverHttps.isPrivateHost("co.uk"));
        assertTrue(DnsOverHttps.isPrivateHost("github.io"));

        assertFalse(DnsOverHttps.isPrivateHost("example.com"));
        assertFalse(DnsOverHttps.isPrivateHost("alice.github.io"));
        assertFalse(DnsOverHttps.isPrivateHost("example.co.uk"));
    }

    private static void assertEffectiveTldPlusOne(String host, String expected) {
        assertEquals(host, expected,
                PublicSuffixDatabase.get().getEffectiveTldPlusOne(host));
    }
}
