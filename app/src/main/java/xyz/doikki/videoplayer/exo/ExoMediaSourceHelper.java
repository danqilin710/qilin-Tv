package xyz.doikki.videoplayer.exo;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.Util;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.datasource.rtmp.RtmpDataSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.smoothstreaming.SsMediaSource;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;

import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.stream.WarmMediaCache;
import com.github.tvbox.osc.playback.buffer.BufferUpstreamDataSourceFactory;
import com.github.tvbox.osc.playback.buffer.LegacyExoBufferHttpDataSourceFactory;
import com.qilin.buffer.core.BufferStream;
import com.qilin.buffer.repository.BufferRepository;
import com.qilin.playback.engine.media3.VodMediaSourceFactory;
import com.qilin.playback.engine.media3.VodPlaybackLifecycleListener;
import com.qilin.playback.engine.vod.VodPlaybackReadCoordinator;
import com.qilin.playback.engine.vod.VodRepresentationIdentity;
import com.qilin.playback.engine.vod.VodRequest;
import com.google.androidx.media3.exoplayer.ext.okhttp.OkHttpDataSource;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.UUID;
import java.util.HashMap;
import java.util.Map;

import okhttp3.OkHttpClient;

public final class ExoMediaSourceHelper {

    private static volatile ExoMediaSourceHelper sInstance;

    private final String mUserAgent;
    private final Context mAppContext;
    private volatile OkHttpClient mOkClient = null;
    private volatile OkHttpClient mCurrentOkClient = null;
    private Cache mCache;
    private volatile BufferUpstreamDataSourceFactory mSharedBufferFactory;
    private volatile VodPlaybackReadCoordinator mVodPlaybackReadCoordinator;

    @SuppressLint("UnsafeOptInUsageError")
    private ExoMediaSourceHelper(Context context) {
        mAppContext = context.getApplicationContext();
        mUserAgent = Util.getUserAgent(mAppContext, mAppContext.getApplicationInfo().name);
    }

    public static ExoMediaSourceHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (ExoMediaSourceHelper.class) {
                if (sInstance == null) {
                    sInstance = new ExoMediaSourceHelper(context);
                }
            }
        }
        return sInstance;
    }

    private static MediaItem getMediaItem(String uri, int errorCode) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(Uri.parse(uri.trim().replace("\\", "")));
        if (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
            builder.setMimeType(MimeTypes.APPLICATION_M3U8);
        return builder.build();
    }

    @SuppressLint("UnsafeOptInUsageError")
    private static synchronized ExtractorsFactory getExtractorsFactory() {
        return new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 3);
    }

    public void setOkClient(OkHttpClient client) {
        mOkClient = client;
        mCurrentOkClient = client;
    }

    public MediaSource getMediaSource(String uri) {
        return getMediaSource(uri, null, false);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers) {
        return getMediaSource(uri, headers, false);
    }

    public MediaSource getMediaSource(String uri, boolean isCache) {
        return getMediaSource(uri, null, isCache);
    }

    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache) {
        return getMediaSource(uri, headers, isCache, -1);
    }

    @SuppressLint("UnsafeOptInUsageError")
    public MediaSource getMediaSource(String uri, Map<String, String> headers, boolean isCache, int errorCode) {
        Uri contentUri = Uri.parse(uri);
        if ("rtmp".equals(contentUri.getScheme())) {
            return new ProgressiveMediaSource.Factory(new RtmpDataSource.Factory())
                    .createMediaSource(MediaItem.fromUri(contentUri));
        } else if ("rtsp".equals(contentUri.getScheme())) {
            return new RtspMediaSource.Factory().createMediaSource(MediaItem.fromUri(contentUri));
        }
        int contentType = inferContentType(uri);
        HttpDataSource.Factory httpFactory = createHttpDataSourceFactory(uri, headers);
        DataSource.Factory factory = isCache
                ? getCacheDataSourceFactory(httpFactory)
                : getDataSourceFactory(httpFactory);

        if (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            return new DefaultMediaSourceFactory(getDataSourceFactory(httpFactory), getExtractorsFactory())
                    .createMediaSource(getMediaItem(uri, errorCode));
        }
        switch (contentType) {
            case C.TYPE_DASH:
                return new DashMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
            case C.TYPE_HLS:
                return new HlsMediaSource.Factory(httpFactory)
                        .setAllowChunklessPreparation(true)
                        .setExtractorFactory(new MyHlsExtractorFactory())
                        .createMediaSource(MediaItem.fromUri(contentUri));
            case C.TYPE_SS:
                return new SsMediaSource.Factory(factory)
                        .createMediaSource(MediaItem.fromUri(contentUri));
            default:
            case C.TYPE_OTHER:
                return new ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(contentUri));
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private int inferContentType(String fileName) {
        if (fileName == null) return C.TYPE_OTHER;
        String normalized = fileName.toLowerCase(java.util.Locale.ROOT);
        Uri uri = Uri.parse(fileName);
        String type = uri.getQueryParameter("type");
        if (type != null) {
            String normalizedType = type.trim().toLowerCase(java.util.Locale.ROOT);
            if ("ss".equals(normalizedType) || "smoothstreaming".equals(normalizedType)) {
                return C.TYPE_SS;
            }
            if ("mpd".equals(normalizedType) || "dash".equals(normalizedType)) {
                return C.TYPE_DASH;
            }
            if ("m3u8".equals(normalizedType) || "hls".equals(normalizedType)) {
                return C.TYPE_HLS;
            }
        }
        if (normalized.contains(".ism/manifest") || normalized.contains(".isml/manifest")) {
            return C.TYPE_SS;
        }
        if (normalized.contains(".mpd") || normalized.contains("type=mpd")
                || normalized.contains("type=dash")) {
            return C.TYPE_DASH;
        }
        if (normalized.contains("m3u8") || normalized.contains("type=hls")) {
            return C.TYPE_HLS;
        }
        return C.TYPE_OTHER;
    }

    @SuppressLint("UnsafeOptInUsageError")
    private DataSource.Factory getCacheDataSourceFactory(HttpDataSource.Factory httpFactory) {
        if (mCache == null) {
            mCache = newCache();
        }
        return new CacheDataSource.Factory()
                .setCache(mCache)
                .setUpstreamDataSourceFactory(getDataSourceFactory(httpFactory))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    @SuppressLint("UnsafeOptInUsageError")
    private Cache newCache() {
        return new SimpleCache(
                new File(FileUtils.getExternalCachePath(), "exo-video-cache"),
                new LeastRecentlyUsedCacheEvictor(512 * 1024 * 1024),
                new StandaloneDatabaseProvider(mAppContext));
    }

    private DataSource.Factory getDataSourceFactory(HttpDataSource.Factory httpFactory) {
        return new DefaultDataSource.Factory(mAppContext, httpFactory);
    }

    /** 按本次播放请求独立构造 WarmMediaDataSource.Factory，消除跨视频 User-Agent / Header 污染。 */
    @SuppressLint("UnsafeOptInUsageError")
    private HttpDataSource.Factory createHttpDataSourceFactory(
            String rootUrl, Map<String, String> headers) {
        return createHttpDataSourceFactory(rootUrl, headers, null);
    }

    private HttpDataSource.Factory createHttpDataSourceFactory(
            String rootUrl, Map<String, String> headers,
            VodRepresentationIdentity handoffIdentity) {
        OkHttpClient client = getPlaybackHttpClient();
        String ua = mUserAgent;
        Map<String, String> cleaned = null;
        if (headers != null && !headers.isEmpty()) {
            cleaned = new HashMap<>(headers.size());
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null) continue;
                String trimmed = v.trim();
                if ("User-Agent".equalsIgnoreCase(k)) {
                    if (!TextUtils.isEmpty(trimmed)) {
                        ua = trimmed;
                    }
                } else {
                    cleaned.put(k, trimmed);
                }
            }
        }
        HttpDataSource.Factory fallbackFactory = new OkHttpDataSource.Factory(client);
        WarmMediaCache.UrlContext context = WarmMediaCache.get().getContext(rootUrl);
        String sourceKey = context == null ? "unknown" : context.sourceKey;
        LegacyExoBufferHttpDataSourceFactory bufferedFactory =
                new LegacyExoBufferHttpDataSourceFactory(
                        getSharedBufferFactory(),
                        fallbackFactory,
                        rootUrl,
                        sourceKey,
                        UUID.randomUUID().toString(),
                        handoffIdentity);
        WarmMediaDataSource.Factory factory =
                new WarmMediaDataSource.Factory(bufferedFactory, WarmMediaCache.get())
                        .setUserAgent(ua);
        if (cleaned != null && !cleaned.isEmpty()) {
            factory.setDefaultRequestProperties(cleaned);
        }
        return factory;
    }

    /** Public adapter entry point for non-Exo legacy readers that must use the shared buffer. */
    public HttpDataSource.Factory createSharedBufferHttpDataSourceFactory(
            String rootUrl, Map<String, String> headers) {
        return createHttpDataSourceFactory(rootUrl, headers);
    }

    /** Builds the progressive Legacy source with a validator carried across a clean Engine handoff. */
    public MediaSource createLegacyVodMediaSource(
            String rootUrl, Map<String, String> headers,
            VodRepresentationIdentity handoffIdentity) {
        if (rootUrl == null || rootUrl.trim().isEmpty()) return null;
        HttpDataSource.Factory httpFactory =
                createHttpDataSourceFactory(rootUrl, headers, handoffIdentity);
        DataSource.Factory dataSourceFactory = getDataSourceFactory(httpFactory);
        return new ProgressiveMediaSource.Factory(dataSourceFactory, getExtractorsFactory())
                .createMediaSource(MediaItem.fromUri(Uri.parse(rootUrl)));
    }

    /**
     * Build the same semantic request identity used by the legacy Exo buffer adapter.
     * This keeps both playback owners on the same host request/buffer identity contract.
     */
    public VodRequest createVodRequest(String rootUrl, Map<String, String> headers) {
        if (rootUrl == null || rootUrl.trim().isEmpty()) return null;
        URI sourceUri;
        try {
            sourceUri = URI.create(rootUrl.trim());
        } catch (RuntimeException invalidUri) {
            return null;
        }
        String scheme = sourceUri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            return null;
        }

        String userAgent = mUserAgent;
        Map<String, String> requestHeaders = new LinkedHashMap<>();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                if ("User-Agent".equalsIgnoreCase(entry.getKey())) {
                    if (!entry.getValue().trim().isEmpty()) userAgent = entry.getValue().trim();
                } else {
                    requestHeaders.put(entry.getKey(), entry.getValue().trim());
                }
            }
        }
        requestHeaders.put("User-Agent", userAgent);

        WarmMediaCache.UrlContext context = WarmMediaCache.get().getContext(rootUrl);
        String sourceKey = context == null || context.sourceKey == null
                || context.sourceKey.trim().isEmpty() ? "unknown" : context.sourceKey.trim();
        String contentId = sha256(rootUrl);
        String variantId = sha256(rootUrl + "|" + sourceKey + "|"
                + LegacyExoBufferHttpDataSourceFactory.headerFingerprint(requestHeaders));
        return VodRequest.builder(
                        "qilintv-legacy-exo-v1", contentId, sourceKey, variantId, sourceUri)
                .headers(requestHeaders)
                .build();
    }

    /** Creates the Engine's progressive MediaSource.Factory over the existing shared cache/buffer. */
    public synchronized MediaSource.Factory createVodMediaSourceFactory(VodRequest request) {
        return createVodMediaSourceFactory(request, null);
    }

    /** Creates an Engine source factory with an explicit host handoff lifecycle callback. */
    public synchronized VodMediaSourceFactory createVodMediaSourceFactory(
            VodRequest request, VodPlaybackLifecycleListener lifecycleListener) {
        if (request == null) return null;
        VodPlaybackReadCoordinator coordinator = getVodPlaybackReadCoordinator();
        if (coordinator == null) return null;
        return new VodMediaSourceFactory(
                coordinator, getExtractorsFactory(), mediaItem -> request)
                .setPlaybackLifecycleListener(lifecycleListener);
    }

    private synchronized VodPlaybackReadCoordinator getVodPlaybackReadCoordinator() {
        if (mVodPlaybackReadCoordinator != null) return mVodPlaybackReadCoordinator;
        if (mCache == null) mCache = newCache();
        if (!(mCache instanceof SimpleCache)) {
            // A caller-installed non-SimpleCache cannot be shared with the Engine API.
            return null;
        }
        OkHttpClient client = mCurrentOkClient != null ? mCurrentOkClient : mOkClient;
        if (client == null) client = new OkHttpClient();
        mVodPlaybackReadCoordinator = new VodPlaybackReadCoordinator(
                (SimpleCache) mCache, client, 5000L, getSharedBufferFactory());
        return mVodPlaybackReadCoordinator;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                result.append(Character.forDigit((item >>> 4) & 0x0f, 16));
                result.append(Character.forDigit(item & 0x0f, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is required by Android", impossible);
        }
    }

    /**
     * Keep one playback OkHttpClient for both the shared-buffer producer and the
     * direct fallback. Creating a client inside the producer supplier discards
     * connection-pool reuse for every HLS segment request.
     *
     * <p>This preserves the existing TLS, DNS, timeout and interceptor policy:
     * only the client lifetime/ownership is unified.
     */
    private OkHttpClient getPlaybackHttpClient() {
        OkHttpClient active = mCurrentOkClient;
        if (active != null) return active;
        OkHttpClient base = mOkClient;
        if (base != null) return base;
        synchronized (this) {
            if (mOkClient == null) {
                mOkClient = new OkHttpClient();
            }
            if (mCurrentOkClient == null) {
                mCurrentOkClient = mOkClient;
            }
            return mCurrentOkClient;
        }
    }

    private BufferUpstreamDataSourceFactory getSharedBufferFactory() {
        BufferUpstreamDataSourceFactory current = mSharedBufferFactory;
        if (current != null) return current;
        synchronized (this) {
            if (mSharedBufferFactory == null) {
                BufferRepository repository = new BufferRepository(
                        BufferRepository.Policy.defaults(), System::currentTimeMillis);
                mSharedBufferFactory = new BufferUpstreamDataSourceFactory(
                        repository,
                        this::getPlaybackHttpClient,
                        BufferStream.Limits.defaults());
            }
            return mSharedBufferFactory;
        }
    }

    public void setCache(Cache cache) {
        this.mCache = cache;
    }

    public void setSocksProxy(String server, int port) {
        if (mOkClient == null) return;
        Proxy proxy = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(server, port));
        mCurrentOkClient = mOkClient.newBuilder().proxy(proxy).build();
    }

    public void clearSocksProxy() {
        mCurrentOkClient = mOkClient;
    }
}
