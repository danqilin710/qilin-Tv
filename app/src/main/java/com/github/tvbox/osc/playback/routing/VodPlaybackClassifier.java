package com.github.tvbox.osc.playback.routing;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Conservative format admission for progressive VOD containers, HLS VOD and DASH VOD. */
public final class VodPlaybackClassifier {
    public enum Format { MP4, PROGRESSIVE, HLS, DASH }
    public enum Reason {
        ACCEPTED_MP4, ACCEPTED_PROGRESSIVE_PATH, ACCEPTED_PROGRESSIVE_CONTENT_TYPE,
        ACCEPTED_HLS_PATH, ACCEPTED_HLS_QUERY, ACCEPTED_HLS_CONTENT_TYPE,
        ACCEPTED_DASH_PATH, ACCEPTED_DASH_QUERY, ACCEPTED_DASH_CONTENT_TYPE,
        REJECTED_EMPTY_URI, REJECTED_INVALID_URI, REJECTED_NON_HTTP_SCHEME,
        REJECTED_MISSING_HOST, REJECTED_CONFLICTING_EVIDENCE, REJECTED_UNCONFIRMED
    }
    public static final class Result {
        private final Format format;
        private final Reason reason;
        private Result(Format format, Reason reason) { this.format = format; this.reason = reason; }
        public boolean isAccepted() { return format != null; }
        public Format format() { return format; }
        public Reason reason() { return reason; }
        @Override public String toString() {
            return "VodClassification{format=" + format + ", reason=" + reason + "}";
        }
    }

    private VodPlaybackClassifier() { }

    public static Result classify(String uriText, String contentType) {
        if (uriText == null || uriText.trim().isEmpty()) return rejected(Reason.REJECTED_EMPTY_URI);
        final URI uri;
        try { uri = URI.create(uriText.trim()); }
        catch (IllegalArgumentException malformed) { return rejected(Reason.REJECTED_INVALID_URI); }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme))) {
            return rejected(Reason.REJECTED_NON_HTTP_SCHEME);
        }
        if (uri.getHost() == null || uri.getHost().trim().isEmpty()) {
            return rejected(Reason.REJECTED_MISSING_HOST);
        }

        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        boolean mp4Path = path.endsWith(".mp4");
        boolean hlsPath = path.endsWith(".m3u8");
        boolean dashPath = path.endsWith(".mpd");
        boolean progressivePath = isSupportedProgressivePath(path);
        boolean transportStreamPath = path.endsWith(".ts");

        // Fragmented/adaptive segments and Smooth Streaming manifests are not standalone
        // progressive VOD entry points. A .ts entry needs an explicit transport-stream MIME
        // because the same suffix is routinely used by HLS segments.
        if (path.endsWith(".m4s") || path.endsWith(".ism") || path.endsWith(".isml")) {
            return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }

        String mime = contentType == null ? ""
                : contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        boolean mp4Mime = "video/mp4".equals(mime) || "application/mp4".equals(mime);
        boolean hlsMime = "application/vnd.apple.mpegurl".equals(mime)
                || "application/x-mpegurl".equals(mime)
                || "audio/mpegurl".equals(mime) || "audio/x-mpegurl".equals(mime);
        boolean dashMime = "application/dash+xml".equals(mime);
        boolean progressiveMime = isSupportedProgressiveMime(mime);
        boolean genericMime = mime.isEmpty() || "application/octet-stream".equals(mime)
                || "binary/octet-stream".equals(mime);

        QueryFormat query = readQueryFormat(uri.getRawQuery());
        if (query == QueryFormat.INVALID) return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        boolean mp4Query = query == QueryFormat.MP4;
        boolean hlsQuery = query == QueryFormat.HLS;
        boolean dashQuery = query == QueryFormat.DASH;

        if (transportStreamPath && !("video/mp2t".equals(mime)
                || "video/mpeg".equals(mime))) {
            return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }

        int positiveFormats = (mp4Path || mp4Mime || mp4Query ? 1 : 0)
                + (hlsPath || hlsMime || hlsQuery ? 1 : 0)
                + (dashPath || dashMime || dashQuery ? 1 : 0)
                + (progressivePath || progressiveMime ? 1 : 0)
                + (transportStreamPath ? 1 : 0);
        if (positiveFormats > 1) return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        if (!genericMime && !mp4Mime && !hlsMime && !dashMime && !progressiveMime) {
            return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }

        if (mp4Path || mp4Mime || mp4Query) {
            Mp4PlaybackClassifier.Result mp4 =
                    Mp4PlaybackClassifier.classify(uriText, contentType);
            return mp4.isAccepted() ? accepted(Format.MP4, Reason.ACCEPTED_MP4)
                    : rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }
        if (hlsPath || hlsMime || hlsQuery) {
            return accepted(Format.HLS, hlsPath ? Reason.ACCEPTED_HLS_PATH
                    : hlsQuery ? Reason.ACCEPTED_HLS_QUERY : Reason.ACCEPTED_HLS_CONTENT_TYPE);
        }
        if (dashPath || dashMime || dashQuery) {
            return accepted(Format.DASH, dashPath ? Reason.ACCEPTED_DASH_PATH
                    : dashQuery ? Reason.ACCEPTED_DASH_QUERY : Reason.ACCEPTED_DASH_CONTENT_TYPE);
        }
        if (progressivePath || progressiveMime || transportStreamPath) {
            return accepted(Format.PROGRESSIVE, progressivePath
                    ? Reason.ACCEPTED_PROGRESSIVE_PATH : Reason.ACCEPTED_PROGRESSIVE_CONTENT_TYPE);
        }
        return rejected(Reason.REJECTED_UNCONFIRMED);
    }

    private static boolean isSupportedProgressivePath(String path) {
        return path.endsWith(".mkv") || path.endsWith(".webm")
                || path.endsWith(".mpg") || path.endsWith(".mpeg")
                || path.endsWith(".flv");
    }

    private static boolean isSupportedProgressiveMime(String mime) {
        return "video/x-matroska".equals(mime)
                || "video/webm".equals(mime)
                || "video/mp2t".equals(mime)
                || "video/mpeg".equals(mime)
                || "video/x-flv".equals(mime);
    }

    private static QueryFormat readQueryFormat(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return QueryFormat.NONE;
        QueryFormat found = QueryFormat.NONE;
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) continue;
            int separator = pair.indexOf('=');
            String rawName = separator < 0 ? pair : pair.substring(0, separator);
            String rawValue = separator < 0 ? "" : pair.substring(separator + 1);
            final String name;
            final String value;
            try {
                name = URLDecoder.decode(rawName, StandardCharsets.UTF_8.name())
                        .trim().toLowerCase(Locale.ROOT);
                value = URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
                        .trim().toLowerCase(Locale.ROOT);
            } catch (Exception malformed) { return QueryFormat.INVALID; }
            if (!("type".equals(name) || "format".equals(name) || "mime".equals(name)
                    || "mime_type".equals(name) || "content-type".equals(name)
                    || "content_type".equals(name) || "media_type".equals(name))) continue;
            QueryFormat current;
            if ("mp4".equals(value) || "video/mp4".equals(value)
                    || "application/mp4".equals(value)) current = QueryFormat.MP4;
            else if ("hls".equals(value) || "m3u8".equals(value)
                    || "application/vnd.apple.mpegurl".equals(value)
                    || "application/x-mpegurl".equals(value)) current = QueryFormat.HLS;
            else if ("dash".equals(value) || "mpd".equals(value)
                    || "application/dash+xml".equals(value)) current = QueryFormat.DASH;
            else continue;
            if (found != QueryFormat.NONE && found != current) return QueryFormat.INVALID;
            found = current;
        }
        return found;
    }

    private static Result accepted(Format format, Reason reason) { return new Result(format, reason); }
    private static Result rejected(Reason reason) { return new Result(null, reason); }
    private enum QueryFormat { NONE, MP4, HLS, DASH, INVALID }
}
