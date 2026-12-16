package com.github.tvbox.osc.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class TrustedSourceRegistryTest {

    @Test
    public void trustedKeyMustExistInCurrentConfigSnapshot() {
        Set<String> trusted = Collections.singleton("bdzy");
        assertEquals(TrustedSourceRegistry.TrustLevel.TRUSTED,
                TrustedSourceRegistry.resolveTrustLevel("bdzy",
                        Collections.singleton("bdzy"), trusted, Collections.emptySet()));
        assertEquals(TrustedSourceRegistry.TrustLevel.UNREVIEWED,
                TrustedSourceRegistry.resolveTrustLevel("bdzy",
                        Collections.emptySet(), trusted, Collections.emptySet()));
    }

    @Test
    public void unreviewedKeyIsNotBlocked() {
        assertEquals(TrustedSourceRegistry.TrustLevel.UNREVIEWED,
                TrustedSourceRegistry.resolveTrustLevel("new-source",
                        Collections.singleton("new-source"),
                        Collections.emptySet(), Collections.emptySet()));
    }

    @Test
    public void explicitBlockTakesPrecedence() {
        Set<String> trusted = Collections.singleton("bdzy");
        Set<String> blocked = Collections.singleton("bdzy");
        assertEquals(TrustedSourceRegistry.TrustLevel.BLOCKED,
                TrustedSourceRegistry.resolveTrustLevel("bdzy",
                        Collections.singleton("bdzy"), trusted, blocked));
    }

    @Test
    public void emptyAndWhitespaceKeysRemainUnreviewed() {
        assertEquals(TrustedSourceRegistry.TrustLevel.UNREVIEWED,
                TrustedSourceRegistry.resolveTrustLevel("  ",
                        new HashSet<>(), Collections.emptySet(), Collections.emptySet()));
        assertEquals(TrustedSourceRegistry.TrustLevel.UNREVIEWED,
                TrustedSourceRegistry.resolveTrustLevel(null,
                        new HashSet<>(), Collections.emptySet(), Collections.emptySet()));
    }
}
