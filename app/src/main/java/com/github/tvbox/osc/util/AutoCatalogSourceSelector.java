package com.github.tvbox.osc.util;

import android.os.Handler;
import android.os.Looper;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.net.SharedHttpClients;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 启动自动优选列表数据来源（备用综合采集站）。
 *
 * <p>冷启动时按 {@link SiteQualityStore} 健康分与综合大站优先顺序，并发轻量探测前 4 个未熔断站点；
 * 第一个返回有效分类目录的最快站点自动成为当前 {@code homeSourceBean}（用于短剧等扩展分类与豆瓣断网兜底），
 * 用户无需手动在弹窗里切换数据源。
 */
public final class AutoCatalogSourceSelector {

    private static final int MAX_CANDIDATES = 4;
    // 启动阶段尽快采用首选/回退源，不让失效站点探测长时间挡住首页内容加载。
    private static final long TIMEOUT_MS = 500L;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(MAX_CANDIDATES);

    public interface Callback {
        void onSelected(SourceBean best);
    }

    private AutoCatalogSourceSelector() {
    }

    /** 并发探测健康综合站点；500ms 内未命中则使用最佳候选作为回退。 */
    public static void selectBestAsync(final Callback callback) {
        final Handler main = new Handler(Looper.getMainLooper());
        final List<SourceBean> candidates = pickCandidates();
        if (candidates.isEmpty()) {
            main.post(() -> callback.onSelected(ApiConfig.get().getHomeSourceBean()));
            return;
        }
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicInteger remaining = new AtomicInteger(candidates.size());
        final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
        final OkHttpClient client = SharedHttpClients.sourceFetcherClient().newBuilder()
                .connectTimeout(1800, TimeUnit.MILLISECONDS)
                .readTimeout(2200, TimeUnit.MILLISECONDS)
                .build();

        final Runnable finishFallback = () -> {
            if (done.compareAndSet(false, true)) {
                cancelAll(calls);
                SourceBean fallback = candidates.get(0);
                ApiConfig.get().setSourceBean(fallback);
                callback.onSelected(fallback);
            }
        };
        main.postDelayed(finishFallback, TIMEOUT_MS);

        for (final SourceBean site : candidates) {
            POOL.execute(() -> {
                if (done.get()) return;
                long t0 = System.currentTimeMillis();
                String url = buildListProbeUrl(site.getApi());
                if (url == null) {
                    if (remaining.decrementAndGet() == 0) main.post(finishFallback);
                    return;
                }
                Call call = client.newCall(new Request.Builder()
                        .url(url)
                        .header("User-Agent", UA.random())
                        .build());
                calls.add(call);
                try (Response resp = call.execute()) {
                    if (done.get()) return;
                    if (resp.isSuccessful()) {
                        ResponseBody body = resp.body();
                        String text = body != null ? body.string() : "";
                        if (hasValidCategories(text)) {
                            long ms = System.currentTimeMillis() - t0;
                            SiteQualityStore.recordProbeSuccess(site.getKey(), ms);
                            if (done.compareAndSet(false, true)) {
                                main.removeCallbacks(finishFallback);
                                cancelAll(calls);
                                main.post(() -> {
                                    ApiConfig.get().setSourceBean(site);
                                    callback.onSelected(site);
                                });
                            }
                            return;
                        }
                    }
                    SiteQualityStore.recordSearchFailure(site.getKey());
                } catch (Throwable ignored) {
                    if (!done.get()) {
                        SiteQualityStore.recordSearchFailure(site.getKey());
                    }
                } finally {
                    if (remaining.decrementAndGet() == 0 && !done.get()) {
                        main.post(finishFallback);
                    }
                }
            });
        }
    }

    static List<SourceBean> pickCandidates() {
        List<SourceBean> all = ApiConfig.get().getSourceBeanList();
        if (all == null || all.isEmpty()) return Collections.emptyList();
        List<SourceBean> healthy = new ArrayList<>();
        List<SourceBean> cooled = new ArrayList<>();
        for (SourceBean sb : all) {
            if (sb == null || sb.getHide() != 0 || sb.getType() != 1) continue;
            if (sb.getApi() == null || !sb.getApi().startsWith("http")) continue;
            // 跳过纯短剧专站作为综合主站候选
            String name = sb.getName() == null ? "" : sb.getName();
            if (name.contains("短剧")) continue;
            if (SiteQualityStore.isCircuitOpen(sb.getKey()) || SiteQualityStore.isSearchCircuitOpen(sb.getKey())) {
                cooled.add(sb);
            } else {
                healthy.add(sb);
            }
        }
        Comparator<SourceBean> byScore = (a, b) -> Double.compare(
                SiteQualityStore.score(b.getKey()),
                SiteQualityStore.score(a.getKey()));
        Collections.sort(healthy, byScore);
        Collections.sort(cooled, byScore);
        List<SourceBean> out = new ArrayList<>();
        for (SourceBean sb : healthy) {
            out.add(sb);
            if (out.size() >= MAX_CANDIDATES) break;
        }
        if (out.isEmpty()) {
            for (SourceBean sb : cooled) {
                out.add(sb);
                if (out.size() >= MAX_CANDIDATES) break;
            }
        }
        return out;
    }

    private static String buildListProbeUrl(String api) {
        if (api == null || api.trim().isEmpty()) return null;
        String base = CategoryRequestUrl.normalize(api);
        return base + (base.contains("?") ? "&ac=list&pg=1" : "?ac=list&pg=1");
    }

    private static boolean hasValidCategories(String json) {
        if (json == null || json.length() < 20) return false;
        try {
            JsonObject root = new Gson().fromJson(json, JsonObject.class);
            if (root == null || !root.has("class") || !root.get("class").isJsonArray()) return false;
            JsonArray arr = root.getAsJsonArray("class");
            return arr.size() >= 3;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void cancelAll(List<Call> calls) {
        synchronized (calls) {
            for (Call c : calls) {
                try {
                    c.cancel();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
