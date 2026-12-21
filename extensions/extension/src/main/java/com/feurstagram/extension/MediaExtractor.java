package com.feurstagram.extension;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Extracts downloadable URLs and metadata from Instagram's obfuscated {@code Media}
 * objects. Every bridge stub below is replaced at patch time by
 * {@code MediaDownloadPatch} with direct Smali reads/calls resolved against the
 * target APK (including Instagram 458's obfuscated {@code Media} model).
 */
public final class MediaExtractor {

    private MediaExtractor() {}

    public enum Kind {
        IMAGE, VIDEO, AUDIO
    }

    public static final class MediaItem {
        public final Kind kind;
        public final String primaryUrl;
        /** Separate DASH audio stream to mux into {@link #primaryUrl}, or null. */
        public final String audioUrl;
        /** Progressive MP4 fallback if DASH download/muxing fails, or null. */
        public final String fallbackUrl;
        public final String username;
        public final String mediaId;
        public final int slideIndex;
        public final int totalSlides;

        public MediaItem(Kind kind, String primaryUrl, String audioUrl, String fallbackUrl,
                         String username, String mediaId, int slideIndex, int totalSlides) {
            this.kind = kind;
            this.primaryUrl = primaryUrl;
            this.audioUrl = audioUrl;
            this.fallbackUrl = fallbackUrl;
            this.username = username;
            this.mediaId = mediaId;
            this.slideIndex = slideIndex;
            this.totalSlides = totalSlides;
        }
    }

    // --- Bridge stubs rewritten at patch time by MediaDownloadPatch ------------

    static boolean isMedia(Object obj) { return false; }
    static List<?> rawCarousel(Object media) { return null; }
    static Object rawImageInfo(Object media) { return null; }
    static List<?> rawVideoVersions(Object media) { return null; }
    static String rawDashManifest(Object media) { return null; }
    static Boolean rawHasAudio(Object media) { return null; }
    static Object rawAudio(Object media) { return null; }
    static String rawMediaId(Object media) { return null; }
    static Object rawUser(Object media) { return null; }

    static List<?> imageCandidates(Object imageInfo) { return null; }
    static String imageUrl(Object extendedImageUrl) { return null; }
    static int imageWidth(Object extendedImageUrl) { return 0; }
    static int imageHeight(Object extendedImageUrl) { return 0; }

    static String videoUrl(Object videoVersion) { return null; }
    static int videoWidth(Object videoVersion) { return 0; }
    static int videoHeight(Object videoVersion) { return 0; }

    static String audioUrl(Object audioIntf) { return null; }
    static String usernameOf(Object user) { return null; }
    static String userIdOf(Object user) { return null; }

    // --- Extraction logic (pure Java, testable on desktop JVM) -----------------

    /** Extract every item of a single post or carousel in highest available quality. */
    public static List<MediaItem> extractAll(Object rootMedia, int sdkInt) {
        if (rootMedia == null) return Collections.emptyList();
        String rootUser = safeUsername(rootMedia);
        String rootId = safeId(rootMedia);
        List<?> children = safeCarousel(rootMedia);
        if (children != null && !children.isEmpty()) {
            List<MediaItem> items = new ArrayList<>(children.size());
            int total = children.size();
            for (int i = 0; i < total; i++) {
                MediaItem item = extractSingle(children.get(i), rootUser, rootId, i, total, sdkInt);
                if (item != null) items.add(item);
            }
            if (!items.isEmpty()) return items;
        }
        MediaItem single = extractSingle(rootMedia, rootUser, rootId, 0, 1, sdkInt);
        return single == null ? Collections.emptyList() : Collections.singletonList(single);
    }

    /** Extract one slide of a carousel (or the single item itself). */
    public static MediaItem extractAt(Object rootMedia, int index, int sdkInt) {
        List<MediaItem> all = extractAll(rootMedia, sdkInt);
        if (all.isEmpty()) return null;
        int safe = Math.max(0, Math.min(index, all.size() - 1));
        return all.get(safe);
    }

    /** Extract a voice-message audio item from a DM audio {@code Media}. */
    public static MediaItem extractVoiceAudio(Object media, String fallbackUser) {
        if (media == null) return null;
        try {
            Object audio = rawAudio(media);
            if (audio == null) return null;
            String url = audioUrl(audio);
            if (url == null || url.trim().isEmpty()) return null;
            String user = safeUsername(media);
            if (user == null || user.isEmpty()) user = fallbackUser;
            return new MediaItem(Kind.AUDIO, url, null, null, user, safeId(media), 0, 1);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Extract a single photo, video, or audio item from one {@code Media} instance. */
    public static MediaItem extractSingle(Object media, String fallbackUser, String fallbackId,
                                          int slideIndex, int totalSlides, int sdkInt) {
        if (media == null) return null;
        String user = safeUsername(media);
        if (user == null || user.isEmpty()) user = fallbackUser;
        String id = safeId(media);
        if (id == null || id.isEmpty()) id = fallbackId;

        // 1. Video (DASH 1080p+ when sharper than progressive, else best progressive MP4).
        VideoPick prog = bestProgressiveVideo(media);
        DashManifest.Selection dash = bestDashVideo(media, sdkInt);
        if (dash != null && (prog == null || dash.shortSide > prog.shortSide)) {
            return new MediaItem(Kind.VIDEO, dash.videoUrl, dash.audioUrl,
                    prog == null ? null : prog.url, user, id, slideIndex, totalSlides);
        }
        if (prog != null) {
            return new MediaItem(Kind.VIDEO, prog.url, null, null, user, id, slideIndex, totalSlides);
        }

        // 2. Photo (highest resolution candidate, stripping unsigned `se=` scan cap).
        String bestImg = bestImageUrl(media);
        if (bestImg != null) {
            return new MediaItem(Kind.IMAGE, bestImg, null, null, user, id, slideIndex, totalSlides);
        }

        // 3. Voice note / standalone audio.
        return extractVoiceAudio(media, user);
    }

    private static final class VideoPick {
        final String url;
        final int shortSide;
        final long pixels;

        VideoPick(String url, int shortSide, long pixels) {
            this.url = url;
            this.shortSide = shortSide;
            this.pixels = pixels;
        }
    }

    private static VideoPick bestProgressiveVideo(Object media) {
        try {
            List<?> versions = rawVideoVersions(media);
            if (versions == null || versions.isEmpty()) return null;
            VideoPick best = null;
            for (Object v : versions) {
                if (v == null) continue;
                String url = videoUrl(v);
                if (url == null || url.trim().isEmpty()) continue;
                int w = Math.max(0, videoWidth(v));
                int h = Math.max(0, videoHeight(v));
                int shortSide = Math.min(w, h);
                long pixels = (long) w * h;
                if (best == null || shortSide > best.shortSide
                        || (shortSide == best.shortSide && pixels > best.pixels)) {
                    best = new VideoPick(url, shortSide, pixels);
                }
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static DashManifest.Selection bestDashVideo(Object media, int sdkInt) {
        try {
            String xml = rawDashManifest(media);
            if (xml == null || xml.isEmpty()) return null;
            Boolean hasAudio = rawHasAudio(media);
            boolean expectAudio = hasAudio == null || hasAudio;
            return DashManifest.selectBest(xml, sdkInt, expectAudio);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String bestImageUrl(Object media) {
        try {
            Object info = rawImageInfo(media);
            if (info == null) return null;
            List<?> candidates = imageCandidates(info);
            if (candidates == null || candidates.isEmpty()) return null;
            String bestUrl = null;
            long bestPixels = -1L;
            for (Object c : candidates) {
                if (c == null) continue;
                String url = imageUrl(c);
                if (url == null || url.trim().isEmpty()) continue;
                int w = Math.max(0, imageWidth(c));
                int h = Math.max(0, imageHeight(c));
                long pixels = (long) w * h;
                if (bestUrl == null || pixels > bestPixels) {
                    bestUrl = url;
                    bestPixels = pixels;
                }
            }
            return bestUrl == null ? null : MediaUrls.wholeImageUrl(bestUrl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<?> safeCarousel(Object media) {
        try {
            return rawCarousel(media);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String safeUsername(Object media) {
        try {
            Object user = rawUser(media);
            return user == null ? null : usernameOf(user);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeId(Object media) {
        try {
            return rawMediaId(media);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Shallow breadth-first lookup of a {@code Media} instance inside a DM item,
     * visual-message wrapper, or viewer state object (max depth 3, bounded).
     */
    public static Object findMedia(Object root) {
        if (root == null) return null;
        if (isMedia(root)) return root;
        Map<Object, Boolean> visited = new IdentityHashMap<>();
        ArrayDeque<Object> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        visited.put(root, Boolean.TRUE);
        queue.add(root);
        depths.add(0);
        while (!queue.isEmpty() && visited.size() < 400) {
            Object current = queue.poll();
            int depth = depths.poll();
            if (depth >= 3) continue;
            for (Class<?> c = current.getClass(); c != null && !isFramework(c); c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(current);
                        if (value == null || visited.containsKey(value)) continue;
                        if (isMedia(value)) return value;
                        if (isFramework(value.getClass())) continue;
                        visited.put(value, Boolean.TRUE);
                        queue.add(value);
                        depths.add(depth + 1);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static boolean isFramework(Class<?> cls) {
        String name = cls.getName();
        return name.startsWith("java.") || name.startsWith("android.")
                || name.startsWith("androidx.") || name.startsWith("kotlin.");
    }
}
