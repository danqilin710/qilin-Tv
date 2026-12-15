package okhttp3.dnsoverhttps;
import static org.junit.Assert.*;
import okhttp3.internal.publicsuffix.PublicSuffixDatabase;
import org.junit.Test;
public class PublicSuffixDatabaseCompatibilityTest {
    @Test public void commonPublicSuffixes(){assertEquals("example.com",PublicSuffixDatabase.get().getEffectiveTldPlusOne("video.example.com"));assertEquals("example.co.uk",PublicSuffixDatabase.get().getEffectiveTldPlusOne("cdn.example.co.uk"));assertEquals("example.com.cn",PublicSuffixDatabase.get().getEffectiveTldPlusOne("example.com.cn"));}
    @Test public void privateSuffixes(){assertEquals("alice.github.io",PublicSuffixDatabase.get().getEffectiveTldPlusOne("img.alice.github.io"));assertEquals("project.appspot.com",PublicSuffixDatabase.get().getEffectiveTldPlusOne("project.appspot.com"));assertEquals("myblog.blogspot.com",PublicSuffixDatabase.get().getEffectiveTldPlusOne("myblog.blogspot.com"));}
    @Test public void publicSuffixOnlyHasNoRegistrableDomain(){assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("com"));assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("co.uk"));assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("github.io"));assertNull(PublicSuffixDatabase.get().getEffectiveTldPlusOne("appspot.com"));}
    @Test public void dohClassificationRetainsExistingRule(){assertTrue(DnsOverHttps.isPrivateHost("com"));assertTrue(DnsOverHttps.isPrivateHost("github.io"));assertFalse(DnsOverHttps.isPrivateHost("alice.github.io"));assertFalse(DnsOverHttps.isPrivateHost("example.co.uk"));}
}
