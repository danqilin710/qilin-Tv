package com.aminography.redirectglide;

import androidx.annotation.Nullable;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Java-call-site compatibility bridge for OkHttp 3.x and 4.x.
 *
 * OkHttp 4 keeps Java source compatibility while Kotlin callers must use
 * properties instead of the deprecated Kotlin methods. Keeping these calls
 * in Java lets the existing Kotlin fetchers use one source form with either
 * OkHttp line.
 */
public final class OkHttpResponseCompat {

    private OkHttpResponseCompat() {
    }

    @Nullable
    public static ResponseBody body(Response response) {
        return response.body();
    }

    public static String message(Response response) {
        return response.message();
    }

    public static int code(Response response) {
        return response.code();
    }
}
