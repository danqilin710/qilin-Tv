package com.github.tvbox.osc.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Process-local, keyed fingerprints for comparing host and Engine request metadata.
 * The random key is never logged or persisted; raw URLs, header values and identities
 * are never emitted by this helper.
 */
public final class PlaybackRequestFingerprint {
    private static final byte[] PROCESS_KEY = createProcessKey();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private PlaybackRequestFingerprint() { }

    public static String url(String value) {
        return fingerprint("url", value);
    }

    public static String identity(String contentId, String sourceId, String variantId) {
        return fingerprint("identity", contentId, sourceId, variantId);
    }

    public static String headers(Map<String, String> headers) {
        List<Map.Entry<String, String>> entries = new ArrayList<>();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                entries.add(new java.util.AbstractMap.SimpleImmutableEntry<>(
                        entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT),
                        entry.getValue() == null ? "" : entry.getValue()));
            }
        }
        Collections.sort(entries, (left, right) -> {
            int nameOrder = left.getKey().compareTo(right.getKey());
            return nameOrder != 0 ? nameOrder : left.getValue().compareTo(right.getValue());
        });
        StringBuilder canonical = new StringBuilder();
        append(canonical, Integer.toString(entries.size()));
        for (Map.Entry<String, String> entry : entries) {
            append(canonical, entry.getKey());
            append(canonical, entry.getValue());
        }
        return fingerprint("headers", canonical.toString());
    }

    private static String fingerprint(String domain, String... values) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(PROCESS_KEY, "HmacSHA256"));
            update(mac, domain);
            for (String value : values) update(mac, value == null ? "" : value);
            byte[] digest = mac.doFinal();
            char[] result = new char[16];
            for (int i = 0; i < 8; i++) {
                int value = digest[i] & 0xff;
                result[i * 2] = HEX[value >>> 4];
                result[i * 2 + 1] = HEX[value & 0x0f];
            }
            return new String(result);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", impossible);
        }
    }

    private static void update(Mac mac, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        mac.update((byte) (bytes.length >>> 24));
        mac.update((byte) (bytes.length >>> 16));
        mac.update((byte) (bytes.length >>> 8));
        mac.update((byte) bytes.length);
        mac.update(bytes);
    }

    private static void append(StringBuilder target, String value) {
        target.append(value.length()).append(':').append(value);
    }

    private static byte[] createProcessKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }
}
