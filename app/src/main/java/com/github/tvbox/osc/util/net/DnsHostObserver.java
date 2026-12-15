package com.github.tvbox.osc.util.net;

import com.github.tvbox.osc.base.App;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Test-branch-only DNS hostname observer.
 *
 * Records unique hostnames to app-private storage. No address, URL, query, user,
 * device identifier, network upload, or external storage is used.
 */
public final class DnsHostObserver {
    private static final int MAX_HOSTS = 4096;
    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8192),
            runnable -> {
                Thread thread = new Thread(runnable, "qilin-dns-host-observer");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.DiscardPolicy()
    );

    private DnsHostObserver() {
    }

    public static void record(String hostname) {
        if (hostname == null) return;
        String host = hostname.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty() || host.length() > 253 || host.indexOf('/') >= 0
                || host.indexOf('?') >= 0 || host.indexOf('@') >= 0
                || host.indexOf('\\n') >= 0 || host.indexOf('\\r') >= 0) return;
        if (SEEN.size() >= MAX_HOSTS || !SEEN.add(host)) return;

        WRITER.execute(() -> append(host));
    }

    private static void append(String host) {
        try {
            App app = App.getInstance();
            if (app == null) return;
            File dir = new File(app.getFilesDir(), "dns-host-observer");
            if (!dir.exists() && !dir.mkdirs()) return;
            File file = new File(dir, "hosts.txt");
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(file, true), StandardCharsets.UTF_8))) {
                writer.write(host);
                writer.newLine();
            }
        } catch (Throwable ignored) {
            // Observation must never affect DNS resolution.
        }
    }
}
