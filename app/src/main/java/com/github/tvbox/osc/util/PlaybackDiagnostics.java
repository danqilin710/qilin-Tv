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
                    out.flush();
                }
            } catch (Throwable ignored) {
                // Diagnostics must never interfere with playback or app lifecycle.
            }
        }
    }

    public static String readRecent(Context context, int maxChars) {
        if (context == null) return "诊断记录不可用";
        StringBuilder result = new StringBuilder();
        File filesDir = context.getApplicationContext().getFilesDir();

        // Put the newest crash report first so a single copy includes the exception
        // message and its first stack frames without requiring a separate TV dialog.
        File crashDir = new File(filesDir, "crash");
        File[] crashFiles = crashDir.listFiles((dir, name) ->
                name.startsWith("crash_") && name.endsWith(".log"));
        if (crashFiles != null && crashFiles.length > 0) {
            java.util.Arrays.sort(crashFiles, (a, b) ->
                    Long.compare(b.lastModified(), a.lastModified()));
            appendFile(result, "最近崩溃堆栈（本机）", crashFiles[0], 12000);
        } else {
            result.append("暂无完整崩溃堆栈文件。\n");
        }

        // Include a shorter event window after the stack trace.
        File playbackFile = new File(new File(filesDir, DIR_NAME), FILE_NAME);
        appendFile(result, "最近播放事件记录", playbackFile, 4000);
        if (result.length() == 0) return "暂无播放诊断记录";
        if (result.length() > maxChars) return result.substring(0, maxChars);
        return result.toString();
    }

    /** Read only the newest crash report so the playback journal cannot crowd out its stack trace. */
    public static String readRecentCrash(Context context, int maxChars) {
        if (context == null) return "崩溃堆栈不可用";
        File crashDir = new File(context.getApplicationContext().getFilesDir(), "crash");
        File[] crashFiles = crashDir.listFiles((dir, name) ->
                name.startsWith("crash_") && name.endsWith(".log"));
        if (crashFiles == null || crashFiles.length == 0) return "暂无崩溃堆栈文件";
        java.util.Arrays.sort(crashFiles, (a, b) ->
                Long.compare(b.lastModified(), a.lastModified()));
        StringBuilder result = new StringBuilder();
        appendFile(result, crashFiles[0].getName(), crashFiles[0],
                Math.max(1024, maxChars));
        if (result.length() == 0) return "最近崩溃文件为空或无法读取";
        if (result.length() > maxChars) {
            // Preserve the exception header and first stack frames; the tail is
            // usually less useful for identifying the original failure.
            return result.substring(0, maxChars);
        }
        return result.toString();
    }

    private static void appendFile(StringBuilder target, String title, File file, int limit) {
        if (file == null || !file.isFile()) return;
        target.append("\n========== ").append(title).append(" ==========\n");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            StringBuilder content = new StringBuilder();
            while ((line = reader.readLine()) != null) content.append(line).append('\n');
            if (content.length() > limit) {
                target.append("（内容较长，以下保留文件开头的异常信息和首段调用栈）\n")
                        .append(content.substring(0, limit));
            } else {
                target.append(content);
            }
        } catch (Throwable ignored) {
            target.append("读取失败\n");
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
