package com.github.tvbox.osc.util;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Small, local-only playback diagnostic journal.
 *
 * <p>Writes only caller-supplied stage names and bounded, non-sensitive details.
 * No URLs, request headers, cookies, tokens, titles, or source identifiers belong here.
 * Files stay in the app-private files directory and are never uploaded.
 */
public final class PlaybackDiagnostics {
    private static final String DIR_NAME = "playback-diagnostics";
    private static final String FILE_NAME = "playback.log";
    private static final long MAX_FILE_BYTES = 256L * 1024L;
    private static final int MAX_ROTATED_FILES = 3;
    private static final Object LOCK = new Object();

    private PlaybackDiagnostics() {
    }

    public static void record(Context context, String stage, String detail) {
        if (context == null || stage == null) return;
        synchronized (LOCK) {
            try {
                File dir = new File(context.getApplicationContext().getFilesDir(), DIR_NAME);
                if (!dir.isDirectory() && !dir.mkdirs()) return;
                File file = new File(dir, FILE_NAME);
                if (file.exists() && file.length() >= MAX_FILE_BYTES) rotate(dir, file);
                String stamp = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
                        .format(new Date());
                String safeStage = sanitize(stage, 48);
                String safeDetail = sanitize(detail, 240);
                byte[] line = (stamp + " stage=" + safeStage
                        + (safeDetail.isEmpty() ? "" : " " + safeDetail) + "\n")
                        .getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(line);
                    out.getFD().sync();
                }
            } catch (Throwable ignored) {
                // Diagnostics must never interfere with playback or app lifecycle.
            }
        }
    }

    public static String readRecent(Context context, int maxChars) {
        if (context == null) return "诊断记录不可用";
        synchronized (LOCK) {
            File file = new File(new File(context.getApplicationContext().getFilesDir(), DIR_NAME), FILE_NAME);
            if (!file.isFile()) return "暂无播放诊断记录";
            StringBuilder result = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    result.append(line).append('\n');
                }
            } catch (Throwable ignored) {
                return "读取播放诊断记录失败";
            }
            if (result.length() > maxChars) {
                return "（仅显示最近内容）\n" + result.substring(result.length() - maxChars);
            }
            return result.toString();
        }
    }

    private static void rotate(File dir, File current) {
        File oldest = new File(dir, FILE_NAME + "." + MAX_ROTATED_FILES);
        //noinspection ResultOfMethodCallIgnored
        oldest.delete();
        for (int i = MAX_ROTATED_FILES - 1; i >= 1; i--) {
            File from = new File(dir, FILE_NAME + "." + i);
            if (from.exists()) {
                File to = new File(dir, FILE_NAME + "." + (i + 1));
                //noinspection ResultOfMethodCallIgnored
                from.renameTo(to);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        current.renameTo(new File(dir, FILE_NAME + ".1"));
    }

    private static String sanitize(String value, int limit) {
        if (value == null) return "";
        StringBuilder safe = new StringBuilder(Math.min(value.length(), limit));
        for (int i = 0; i < value.length() && safe.length() < limit; i++) {
            char c = value.charAt(i);
            if (c >= 32 && c != 127) safe.append(c);
            else safe.append('_');
        }
        return safe.toString().replace("://", ":/ /");
    }
}
