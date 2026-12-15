package com.github.tvbox.osc.util;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Runtime bridge for OkHttp 3.x and 4.x Java-visible API differences.
 *
 * Reflection keeps this class compilable against the current OkHttp 3.12.11
 * baseline while allowing the isolated OkHttp 4.12.0 validation to exercise
 * the corresponding Kotlin-backed APIs.
 */
public final class OkHttpCompatibility {
    private OkHttpCompatibility() {
    }

    public static String userAgent() {
        try {
            Class<?> legacyVersion = Class.forName("okhttp3.internal.Version");
            Method userAgent = legacyVersion.getMethod("userAgent");
            return (String) userAgent.invoke(null);
        } catch (ReflectiveOperationException legacyUnavailable) {
            try {
                Class<?> okHttp = Class.forName("okhttp3.OkHttp");
                Field version = okHttp.getField("VERSION");
                return "okhttp/" + version.get(null);
            } catch (ReflectiveOperationException modernUnavailable) {
                modernUnavailable.addSuppressed(legacyUnavailable);
                throw new IllegalStateException("Unable to determine OkHttp user agent", modernUnavailable);
            }
        }
    }

    public static String effectiveTldPlusOne(String host) {
        try {
            Class<?> databaseClass = Class.forName("okhttp3.internal.publicsuffix.PublicSuffixDatabase");
            Object database;
            try {
                Method legacyGet = databaseClass.getMethod("get");
                database = legacyGet.invoke(null);
            } catch (NoSuchMethodException legacyMethodUnavailable) {
                Field companionField = databaseClass.getField("Companion");
                Object companion = companionField.get(null);
                Method companionGet = companion.getClass().getMethod("get");
                database = companionGet.invoke(companion);
            }
            Method lookup = databaseClass.getMethod("getEffectiveTldPlusOne", String.class);
            return (String) lookup.invoke(database, host);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to query OkHttp public suffix database", e);
        }
    }
}
