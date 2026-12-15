package okhttp3.dnsoverhttps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.github.tvbox.osc.util.OkHttpCompatibility;
import org.junit.Test;

public class PublicSuffixDatabaseCompatibilityTest {
    @Test
    public void commonPublicSuffixes() {
        assertEquals("example.com", OkHttpCompatibility.effectiveTldPlusOne("video.example.com"));
        assertEquals("example.co.uk", OkHttpCompatibility.effectiveTldPlusOne("cdn.example.co.uk"));
        assertEquals("example.com.cn", OkHttpCompatibility.effectiveTldPlusOne("example.com.cn"));
    }

    @Test
    public void privateSuffixes() {
        assertEquals("alice.github.io", OkHttpCompatibility.effectiveTldPlusOne("img.alice.github.io"));
        assertEquals("project.appspot.com", OkHttpCompatibility.effectiveTldPlusOne("project.appspot.com"));
        assertEquals("myblog.blogspot.com", OkHttpCompatibility.effectiveTldPlusOne("myblog.blogspot.com"));
    }

    @Test
    public void publicSuffixOnlyHasNoRegistrableDomain() {
        assertNull(OkHttpCompatibility.effectiveTldPlusOne("com"));
        assertNull(OkHttpCompatibility.effectiveTldPlusOne("co.uk"));
        assertNull(OkHttpCompatibility.effectiveTldPlusOne("github.io"));
        assertNull(OkHttpCompatibility.effectiveTldPlusOne("appspot.com"));
    }

    @Test
    public void dohClassificationRetainsExistingRule() {
        assertTrue(DnsOverHttps.isPrivateHost("com"));
        assertTrue(DnsOverHttps.isPrivateHost("github.io"));
        assertFalse(DnsOverHttps.isPrivateHost("alice.github.io"));
        assertFalse(DnsOverHttps.isPrivateHost("example.co.uk"));
    }
}
