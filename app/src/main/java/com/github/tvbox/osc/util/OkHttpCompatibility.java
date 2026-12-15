package com.github.tvbox.osc.util;

import okhttp3.OkHttp;
import okhttp3.internal.publicsuffix.PublicSuffixDatabase;

/**
 * Small Java bridge for OkHttp 4.x APIs whose old OkHttp 3.x internal entry
 * points are not exposed with the same Java signatures.
 */
public final class OkHttpCompatibility {
    private OkHttpCompatibility() {
    }

    public static String userAgent() {
        return "okhttp/" + OkHttp.VERSION;
    }

    public static String effectiveTldPlusOne(String host) {
        return PublicSuffixDatabase.Companion.get().getEffectiveTldPlusOne(host);
    }
}
