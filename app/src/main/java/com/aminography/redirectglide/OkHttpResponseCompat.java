package com.aminography.redirectglide;

import androidx.annotation.Nullable;
import okhttp3.Response;
import okhttp3.ResponseBody;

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
