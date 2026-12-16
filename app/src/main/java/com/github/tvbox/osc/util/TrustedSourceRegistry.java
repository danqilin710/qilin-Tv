package com.github.tvbox.osc.util;

import android.content.Context;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Runtime snapshot of source trust policy.
 *
 * <p>The policy is bundled with the app and is deliberately independent from remote
 * qilintv.json. A source absent from the trusted list remains UNREVIEWED, not blocked.
 */
public final class TrustedSourceRegistry {
    public enum TrustLevel {
        TRUSTED,
        UNREVIEWED,
        BLOCKED
    }

    private static final String POLICY_ASSET = "trusted_sources.json";

    private static volatile Set<String> trustedSourceKeys = Collections.emptySet();
    private static volatile Set<String> blockedSourceKeys = Collections.emptySet();
    private static volatile Set<String> activeSourceKeys = Collections.emptySet();
    private static volatile boolean policyLoaded;
    private static volatile String snapshotVersion = "";

    private TrustedSourceRegistry() {
    }

    /**
     * Rebuilds the active-source snapshot after a complete configuration parse.
     * The bundled policy is loaded once; remote configuration can never grant trust.
     */
    public static synchronized void refresh(Context context, Collection<String> sourceKeys,
                                            String configRevision) {
        if (!policyLoaded && context != null) {
            loadPolicy(context);
        }

        Set<String> active = new HashSet<>();
        if (sourceKeys != null) {
            for (String sourceKey : sourceKeys) {
                String normalized = normalizeKey(sourceKey);
                if (normalized != null) {
                    active.add(normalized);
                }
            }
        }
        activeSourceKeys = Collections.unmodifiableSet(active);
        snapshotVersion = configRevision == null ? "" : configRevision;
    }

    public static TrustLevel getTrustLevel(String sourceKey) {
        return resolveTrustLevel(sourceKey, activeSourceKeys,
                trustedSourceKeys, blockedSourceKeys);
    }

    public static boolean isTrustedSource(String sourceKey) {
        return getTrustLevel(sourceKey) == TrustLevel.TRUSTED;
    }

    public static String getSnapshotVersion() {
        return snapshotVersion;
    }

    static TrustLevel resolveTrustLevel(String sourceKey, Set<String> active,
                                        Set<String> trusted, Set<String> blocked) {
        String key = normalizeKey(sourceKey);
        if (key == null) {
            return TrustLevel.UNREVIEWED;
        }
        if (blocked != null && blocked.contains(key)) {
            return TrustLevel.BLOCKED;
        }
        if (active != null && active.contains(key)
                && trusted != null && trusted.contains(key)) {
            return TrustLevel.TRUSTED;
        }
        return TrustLevel.UNREVIEWED;
    }

    private static void loadPolicy(Context context) {
        Set<String> trusted = Collections.emptySet();
        Set<String> blocked = Collections.emptySet();
        try (InputStream input = context.getAssets().open(POLICY_ASSET);
             Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            JsonObject root = new Gson().fromJson(reader, JsonObject.class);
            trusted = readKeys(root, "trustedSourceKeys");
            blocked = readKeys(root, "blockedSourceKeys");
        } catch (Exception ignored) {
            // Fail open for playback: a missing or malformed policy grants no trust
            // and creates no implicit blocks.
        }
        trustedSourceKeys = Collections.unmodifiableSet(trusted);
        blockedSourceKeys = Collections.unmodifiableSet(blocked);
        policyLoaded = true;
    }

    private static Set<String> readKeys(JsonObject root, String fieldName) {
        Set<String> keys = new HashSet<>();
        if (root == null || !root.has(fieldName) || !root.get(fieldName).isJsonArray()) {
            return keys;
        }
        JsonArray array = root.getAsJsonArray(fieldName);
        for (JsonElement element : array) {
            if (element != null && element.isJsonPrimitive()
                    && element.getAsJsonPrimitive().isString()) {
                String key = normalizeKey(element.getAsString());
                if (key != null) {
                    keys.add(key);
                }
            }
        }
        return keys;
    }

    private static String normalizeKey(String sourceKey) {
        if (sourceKey == null) {
            return null;
        }
        String key = sourceKey.trim();
        return key.isEmpty() ? null : key;
    }
}
