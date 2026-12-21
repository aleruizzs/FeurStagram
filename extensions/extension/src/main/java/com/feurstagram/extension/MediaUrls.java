package com.feurstagram.extension;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure URL and filename helpers for Instagram CDN media downloads.
 */
public final class MediaUrls {

    private MediaUrls() {}

    /**
     * Strips the unsigned {@code se=} parameter from Instagram/Meta CDN image URLs
     * so the CDN serves the full stored image instead of dropping the final
     * progressive scan or Ultra HDR gain map. Signed query values are kept
     * byte-for-byte intact (no re-encoding).
     */
    public static String wholeImageUrl(String url) {
        if (url == null || url.isEmpty()) return url;
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return url;
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return url;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if (!lowerHost.equals("cdninstagram.com")
                    && !lowerHost.endsWith(".cdninstagram.com")
                    && !lowerHost.endsWith(".fbcdn.net")) {
                return url;
            }
        } catch (Throwable t) {
            return url;
        }

        int qStart = url.indexOf('?');
        if (qStart < 0) return url;
        int hashStart = url.indexOf('#', qStart + 1);
        String base = url.substring(0, qStart);
        String query = hashStart < 0 ? url.substring(qStart + 1) : url.substring(qStart + 1, hashStart);
        String fragment = hashStart < 0 ? "" : url.substring(hashStart);

        String[] parts = query.split("&", -1);
        List<String> kept = new ArrayList<>(parts.length);
        boolean removed = false;
        for (String part : parts) {
            if (part.startsWith("se=")) {
                removed = true;
            } else {
                kept.add(part);
            }
        }
        if (!removed) return url;
        if (kept.isEmpty()) return base + fragment;
        StringBuilder out = new StringBuilder(url.length());
        out.append(base).append('?');
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) out.append('&');
            out.append(kept.get(i));
        }
        out.append(fragment);
        return out.toString();
    }

    /**
     * CDN link expiry timestamp in epoch milliseconds parsed from the {@code oe=}
     * hex query parameter, or 0 when absent/unparseable.
     */
    public static long expiresAtMillis(String url) {
        if (url == null) return 0L;
        int idx = url.indexOf("oe=");
        while (idx >= 0) {
            if (idx > 0 && (url.charAt(idx - 1) == '?' || url.charAt(idx - 1) == '&')) {
                int start = idx + 3;
                int end = start;
                while (end < url.length() && Character.digit(url.charAt(end), 16) >= 0) end++;
                if (end > start) {
                    try {
                        return Long.parseLong(url.substring(start, end), 16) * 1000L;
                    } catch (NumberFormatException ignored) {
                        return 0L;
                    }
                }
                return 0L;
            }
            idx = url.indexOf("oe=", idx + 3);
        }
        return 0L;
    }

    public static boolean isExpired(String url, long nowMillis) {
        long expiry = expiresAtMillis(url);
        return expiry > 0L && expiry <= nowMillis;
    }

    /** Sanitize a username or ID segment for filenames and directory names. */
    public static String safeToken(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder();
        boolean prevUnderscore = false;
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-') {
                sb.append(c);
                prevUnderscore = false;
            } else if (!prevUnderscore && sb.length() > 0) {
                sb.append('_');
                prevUnderscore = true;
            }
        }
        int start = 0;
        int end = sb.length();
        while (start < end && (sb.charAt(start) == '.' || sb.charAt(start) == '_')) start++;
        while (end > start && (sb.charAt(end - 1) == '.' || sb.charAt(end - 1) == '_')) end--;
        return end > start ? sb.substring(start, end) : fallback;
    }

    /** Strip Instagram's {@code _<userId>} suffix from a composite media id. */
    public static String shortMediaId(String mediaId) {
        if (mediaId == null || mediaId.isEmpty()) return null;
        int underscore = mediaId.indexOf('_');
        return underscore > 0 ? mediaId.substring(0, underscore) : mediaId;
    }

    /** Build a safe output filename such as {@code user_123456.mp4} or {@code user_123456_2.jpg}. */
    public static String fileName(String username, String mediaId, int slideIndex, int totalSlides,
                                  long fallbackTimestamp, String ext) {
        String user = safeToken(username, "instagram");
        String id = safeToken(shortMediaId(mediaId), String.valueOf(fallbackTimestamp));
        String suffix = totalSlides > 1 ? "_" + (slideIndex + 1) : "";
        String dotExt = ext != null && ext.startsWith(".") ? ext : "." + (ext == null ? "bin" : ext);
        return user + "_" + id + suffix + dotExt;
    }
}
