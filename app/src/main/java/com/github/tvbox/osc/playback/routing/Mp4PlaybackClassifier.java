package com.github.tvbox.osc.playback.routing;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Conservative admission check for the Debug progressive-MP4 route.
 *
 * This class is intentionally independent of Android, Media3, and the existing
 * source/sniffing rules. It never performs a network request. Missing or
 * ambiguous evidence must remain on the legacy Doikki path.
 */
public final class Mp4PlaybackClassifier {

    public enum Reason {
        ACCEPTED_PATH_EXTENSION,
        ACCEPTED_QUERY_TYPE,
        ACCEPTED_CONTENT_TYPE,
        REJECTED_EMPTY_URI,
        REJECTED_INVALID_URI,
        REJECTED_NON_HTTP_SCHEME,
        REJECTED_MISSING_HOST,
        REJECTED_KNOWN_NON_MP4_PATH,
        REJECTED_CONFLICTING_EVIDENCE,
        REJECTED_UNCONFIRMED
    }

    public static final class Result {
        private final boolean accepted;
        private final Reason reason;

        private Result(boolean accepted, Reason reason) {
            this.accepted = accepted;
            this.reason = reason;
        }

        public boolean isAccepted() {
            return accepted;
        }

        public Reason reason() {
            return reason;
        }

        @Override
        public String toString() {
            return "Mp4Classification{accepted=" + accepted + ", reason=" + reason + "}";
        }
    }

    private Mp4PlaybackClassifier() {
    }

    /**
     * Classifies an already-resolved playback URI. contentType may be null when
     * the existing playback path has not obtained response metadata.
     */
    public static Result classify(String uriText, String contentType) {
        if (uriText == null || uriText.trim().isEmpty()) {
            return rejected(Reason.REJECTED_EMPTY_URI);
        }

        final URI uri;
        try {
            uri = URI.create(uriText.trim());
        } catch (IllegalArgumentException malformed) {
            return rejected(Reason.REJECTED_INVALID_URI);
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            return rejected(Reason.REJECTED_NON_HTTP_SCHEME);
        }
        if (uri.getHost() == null || uri.getHost().trim().isEmpty()) {
            return rejected(Reason.REJECTED_MISSING_HOST);
        }

        String path = uri.getPath();
        String normalizedPath = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (hasKnownNonMp4Extension(normalizedPath)) {
            return rejected(Reason.REJECTED_KNOWN_NON_MP4_PATH);
        }

        boolean pathMp4 = normalizedPath.endsWith(".mp4");
        QueryType queryType = readQueryType(uri.getRawQuery());
        if (queryType == QueryType.INVALID || queryType == QueryType.NON_MP4) {
            return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }

        MimeType mimeType = parseMimeType(contentType);
        if (mimeType == MimeType.NON_MP4) {
            return rejected(Reason.REJECTED_CONFLICTING_EVIDENCE);
        }

        int positiveEvidence = 0;
        Reason acceptedReason = Reason.REJECTED_UNCONFIRMED;
        if (pathMp4) {
            positiveEvidence++;
            acceptedReason = Reason.ACCEPTED_PATH_EXTENSION;
        }
        if (queryType == QueryType.MP4) {
            positiveEvidence++;
            acceptedReason = Reason.ACCEPTED_QUERY_TYPE;
        }
        if (mimeType == MimeType.MP4) {
            positiveEvidence++;
            acceptedReason = Reason.ACCEPTED_CONTENT_TYPE;
        }

        if (positiveEvidence == 0) {
            return rejected(Reason.REJECTED_UNCONFIRMED);
        }
        return new Result(true, acceptedReason);
    }

    private static QueryType readQueryType(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return QueryType.NONE;

        QueryType found = QueryType.NONE;
        String[] pairs = rawQuery.split("&");
        for (String pair : pairs) {
            if (pair.isEmpty()) continue;
            int separator = pair.indexOf('=');
            String rawName = separator < 0 ? pair : pair.substring(0, separator);
            String rawValue = separator < 0 ? "" : pair.substring(separator + 1);
            String name = decode(rawName);
            String value = decode(rawValue);
            if (name == null || value == null) return QueryType.INVALID;

            String normalizedName = name.trim().toLowerCase(Locale.ROOT);
            if (!isMediaTypeParameter(normalizedName)) continue;

            String normalizedValue = value.trim().toLowerCase(Locale.ROOT);
            QueryType current;
            if ("mp4".equals(normalizedValue)
                    || "video/mp4".equals(normalizedValue)
                    || "application/mp4".equals(normalizedValue)) {
                current = QueryType.MP4;
            } else if ("m3u8".equals(normalizedValue)
                    || "hls".equals(normalizedValue)
                    || "mpd".equals(normalizedValue)
                    || "dash".equals(normalizedValue)
                    || "ts".equals(normalizedValue)
                    || "mkv".equals(normalizedValue)
                    || "flv".equals(normalizedValue)) {
                current = QueryType.NON_MP4;
            } else {
                // An unrelated value is not affirmative MP4 evidence.
                continue;
            }

            if (found != QueryType.NONE && found != current) return QueryType.INVALID;
            found = current;
        }
        return found;
    }

    private static boolean isMediaTypeParameter(String name) {
        return "type".equals(name)
                || "format".equals(name)
                || "mime".equals(name)
                || "mime_type".equals(name)
                || "content-type".equals(name)
                || "content_type".equals(name)
                || "media_type".equals(name);
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (Exception malformed) {
            return null;
        }
    }

    private static MimeType parseMimeType(String contentType) {
        if (contentType == null || contentType.trim().isEmpty()) return MimeType.NONE;
        String value = contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        if ("video/mp4".equals(value) || "application/mp4".equals(value)) {
            return MimeType.MP4;
        }
        if (value.startsWith("text/")
                || "application/vnd.apple.mpegurl".equals(value)
                || "application/x-mpegurl".equals(value)
                || "application/dash+xml".equals(value)
                || "video/mp2t".equals(value)
                || "video/x-matroska".equals(value)
                || "video/x-flv".equals(value)) {
            return MimeType.NON_MP4;
        }
        // Only generic binary MIME types are neutral. A declared but different
        // media/application type conflicts with MP4 admission.
        if ("application/octet-stream".equals(value)
                || "binary/octet-stream".equals(value)) {
            return MimeType.NONE;
        }
        return MimeType.NON_MP4;
    }

    private static boolean hasKnownNonMp4Extension(String path) {
        return path.endsWith(".m3u8")
                || path.endsWith(".m3u")
                || path.endsWith(".mpd")
                || path.endsWith(".m4s")
                || path.endsWith(".ts")
                || path.endsWith(".mkv")
                || path.endsWith(".flv")
                || path.endsWith(".avi")
                || path.endsWith(".mov")
                || path.endsWith(".webm")
                || path.endsWith(".mpg")
                || path.endsWith(".mpeg")
                || path.endsWith(".wmv")
                || path.endsWith(".ism")
                || path.endsWith(".isml");
    }

    private static Result rejected(Reason reason) {
        return new Result(false, reason);
    }

    private enum QueryType {
        NONE,
        MP4,
        NON_MP4,
        INVALID
    }

    private enum MimeType {
        NONE,
        MP4,
        NON_MP4
    }
}
