package com.github.tvbox.osc.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/** Diagnostic identifiers and privacy-safe URL fingerprints. No playback decisions are made here. */
public final class PlaybackObservation {
    private static final AtomicLong IDS = new AtomicLong();

    private PlaybackObservation() {
    }

    public static String newId(String prefix) {
        String safePrefix = prefix == null ? "obs" : prefix.replaceAll("[^A-Za-z0-9_-]", "_");
        return safePrefix + "-" + IDS.incrementAndGet();
    }

    public static String hashUrl(String value) {
        if (value == null || value.isEmpty()) return "-";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(16);
            for (int i = 0; i < 8; i++) out.append(String.format(Locale.ROOT, "%02x", digest[i]));
            return out.toString();
        } catch (Throwable ignored) {
            return Integer.toHexString(value.hashCode());
        }
    }

    public static String threadName() {
        String name = Thread.currentThread().getName();
        return name == null ? "unknown" : name.replaceAll("[^A-Za-z0-9_.:-]", "_");
    }
}
