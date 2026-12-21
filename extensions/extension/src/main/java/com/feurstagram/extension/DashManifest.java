package com.feurstagram.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight, zero-dependency MPD (DASH) manifest parser for Instagram videos.
 *
 * Instagram often caps progressive {@code video_versions} at 720p while serving
 * 1080p+ video and separate AAC audio as single-file {@code <BaseURL>} tracks in
 * {@code video_dash_manifest}. Only tracks whose codec can be muxed by Android's
 * built-in {@code MediaMuxer} on the running API level are selected.
 */
public final class DashManifest {

    private DashManifest() {}

    public static final class Selection {
        public final String videoUrl;
        public final String audioUrl;
        public final int width;
        public final int height;
        public final int shortSide;
        public final String codecs;

        Selection(String videoUrl, String audioUrl, int width, int height, String codecs) {
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.width = width;
            this.height = height;
            this.shortSide = Math.min(width, height);
            this.codecs = codecs;
        }
    }

    private static final class Track {
        final boolean video;
        final String codecs;
        final int codecPriority;
        final int width;
        final int height;
        final int bandwidth;
        final String url;

        Track(boolean video, String codecs, int codecPriority, int width, int height, int bandwidth, String url) {
            this.video = video;
            this.codecs = codecs;
            this.codecPriority = codecPriority;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.url = url;
        }

        int shortSide() {
            return Math.min(width, height);
        }

        long pixels() {
            return (long) width * height;
        }
    }

    /**
     * Select the best remuxable video + audio pair from the first {@code <Period>}
     * of {@code manifest}, or {@code null} when no compatible track exists (or when
     * {@code expectAudio} is true and no compatible audio track is present).
     */
    public static Selection selectBest(String manifest, int sdkInt, boolean expectAudio) {
        if (manifest == null || manifest.isEmpty()) return null;
        List<Track> videos = new ArrayList<>();
        List<Track> audios = new ArrayList<>();
        parseFirstPeriod(manifest, sdkInt, videos, audios);
        if (videos.isEmpty()) return null;

        Track bestAudio = pickBestAudio(audios);
        if (expectAudio && bestAudio == null) return null;

        Track bestVideo = pickBestVideo(videos);
        if (bestVideo == null) return null;
        return new Selection(
                bestVideo.url,
                bestAudio == null ? null : bestAudio.url,
                bestVideo.width,
                bestVideo.height,
                bestVideo.codecs);
    }

    private static Track pickBestVideo(List<Track> videos) {
        Track best = null;
        for (Track t : videos) {
            if (best == null) {
                best = t;
                continue;
            }
            int cmp = Integer.compare(t.shortSide(), best.shortSide());
            if (cmp == 0) cmp = Long.compare(t.pixels(), best.pixels());
            if (cmp == 0) cmp = Integer.compare(t.codecPriority, best.codecPriority);
            if (cmp == 0) cmp = Integer.compare(t.bandwidth, best.bandwidth);
            if (cmp > 0) best = t;
        }
        return best;
    }

    private static Track pickBestAudio(List<Track> audios) {
        Track best = null;
        for (Track t : audios) {
            if (best == null) {
                best = t;
                continue;
            }
            int cmp = Integer.compare(t.codecPriority, best.codecPriority);
            if (cmp == 0) cmp = Integer.compare(t.bandwidth, best.bandwidth);
            if (cmp > 0) best = t;
        }
        return best;
    }

    /** Higher value = preferred when resolution ties. 0 = unsupported on sdkInt. */
    static int videoCodecPriority(String codecs, int sdkInt) {
        if (codecs == null) return 0;
        String base = codecPrefix(codecs);
        if ("avc1".equals(base) || "avc3".equals(base)) return 3;
        if (("hev1".equals(base) || "hvc1".equals(base)) && sdkInt >= 24) return 2;
        if ("av01".equals(base) && sdkInt >= 34) return 1;
        return 0;
    }

    /** Higher value = preferred AAC profile for universal MP4 playback. 0 = unsupported. */
    static int audioCodecPriority(String codecs) {
        if (codecs == null) return 0;
        String lower = codecs.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("mp4a.40.2")) return 3; // AAC-LC
        if (lower.startsWith("mp4a.40.5")) return 2; // HE-AAC
        if (lower.startsWith("mp4a")) return 1;
        return 0;
    }

    private static String codecPrefix(String codecs) {
        String lower = codecs.trim().toLowerCase(Locale.ROOT);
        int dot = lower.indexOf('.');
        return dot > 0 ? lower.substring(0, dot) : lower;
    }

    private static void parseFirstPeriod(String xml, int sdkInt, List<Track> videos, List<Track> audios) {
        String setMime = "";
        String setCodecs = "";
        boolean inRep = false;
        boolean repVideo = false;
        boolean repAudio = false;
        String repCodecs = "";
        int repWidth = 0;
        int repHeight = 0;
        int repBandwidth = 0;
        String repUrl = null;
        boolean sawPeriod = false;

        int len = xml.length();
        int i = 0;
        while (i < len) {
            int lt = xml.indexOf('<', i);
            if (lt < 0) break;
            if (xml.startsWith("<!--", lt)) {
                int end = xml.indexOf("-->", lt + 4);
                i = end < 0 ? len : end + 3;
                continue;
            }
            if (xml.startsWith("<?", lt)) {
                int end = xml.indexOf("?>", lt + 2);
                i = end < 0 ? len : end + 2;
                continue;
            }
            if (xml.startsWith("<![CDATA[", lt)) {
                int end = xml.indexOf("]]>", lt + 9);
                i = end < 0 ? len : end + 3;
                continue;
            }
            int gt = findTagEnd(xml, lt + 1);
            if (gt < 0) break;

            String tagBody = xml.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (tagBody.isEmpty()) continue;

            boolean closing = tagBody.charAt(0) == '/';
            boolean selfClosing = !closing && tagBody.charAt(tagBody.length() - 1) == '/';
            if (closing) tagBody = tagBody.substring(1).trim();
            if (selfClosing) tagBody = tagBody.substring(0, tagBody.length() - 1).trim();

            String tagName = localName(readTagName(tagBody));
            if (closing) {
                if ("Period".equals(tagName) && sawPeriod) {
                    return;
                }
                if ("AdaptationSet".equals(tagName)) {
                    setMime = "";
                    setCodecs = "";
                } else if ("Representation".equals(tagName)) {
                    if (inRep && repUrl != null && !repUrl.isEmpty()) {
                        if (repVideo) {
                            int prio = videoCodecPriority(repCodecs, sdkInt);
                            if (prio > 0 && repWidth > 0 && repHeight > 0) {
                                videos.add(new Track(true, repCodecs, prio, repWidth, repHeight, repBandwidth, repUrl));
                            }
                        } else if (repAudio) {
                            int prio = audioCodecPriority(repCodecs);
                            if (prio > 0) {
                                audios.add(new Track(false, repCodecs, prio, 0, 0, repBandwidth, repUrl));
                            }
                        }
                    }
                    inRep = false;
                    repUrl = null;
                }
                continue;
            }

            if ("Period".equals(tagName)) {
                sawPeriod = true;
            } else if ("AdaptationSet".equals(tagName)) {
                setMime = attr(tagBody, "mimeType", "");
                setCodecs = attr(tagBody, "codecs", "");
            } else if ("Representation".equals(tagName) && !selfClosing) {
                String mime = attr(tagBody, "mimeType", setMime);
                repCodecs = attr(tagBody, "codecs", setCodecs);
                repWidth = parseInt(attr(tagBody, "width", "0"));
                repHeight = parseInt(attr(tagBody, "height", "0"));
                repBandwidth = parseInt(attr(tagBody, "bandwidth", "0"));
                String lowerMime = mime.toLowerCase(Locale.ROOT);
                repVideo = lowerMime.startsWith("video/") || (lowerMime.isEmpty() && repWidth > 0 && repHeight > 0);
                repAudio = lowerMime.startsWith("audio/") || (lowerMime.isEmpty() && !repVideo && audioCodecPriority(repCodecs) > 0);
                repUrl = null;
                inRep = true;
            } else if ("BaseURL".equals(tagName) && inRep && !selfClosing) {
                int close = indexOfClosingTag(xml, i, "BaseURL");
                if (close < 0) break;
                String raw = xml.substring(i, close).trim();
                if (raw.startsWith("<![CDATA[") && raw.endsWith("]]>")) {
                    raw = raw.substring(9, raw.length() - 3).trim();
                } else {
                    raw = unescapeXml(raw);
                }
                if (raw.startsWith("http://") || raw.startsWith("https://")) {
                    repUrl = raw;
                }
                int closeGt = xml.indexOf('>', close);
                i = closeGt < 0 ? len : closeGt + 1;
            }
        }
    }

    private static int findTagEnd(String xml, int from) {
        char quote = 0;
        for (int i = from; i < xml.length(); i++) {
            char c = xml.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static String readTagName(String body) {
        int end = 0;
        while (end < body.length() && !Character.isWhitespace(body.charAt(end))) end++;
        return body.substring(0, end);
    }

    private static String localName(String name) {
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static int indexOfClosingTag(String xml, int from, String tagName) {
        int pos = from;
        while (pos < xml.length()) {
            int idx = xml.indexOf("</", pos);
            if (idx < 0) return -1;
            int gt = xml.indexOf('>', idx + 2);
            if (gt < 0) return -1;
            String name = localName(xml.substring(idx + 2, gt).trim());
            if (tagName.equals(name)) return idx;
            pos = gt + 1;
        }
        return -1;
    }

    private static String attr(String tagBody, String name, String fallback) {
        int pos = 0;
        while (pos < tagBody.length() && !Character.isWhitespace(tagBody.charAt(pos))) pos++;
        while (pos < tagBody.length()) {
            while (pos < tagBody.length() && Character.isWhitespace(tagBody.charAt(pos))) pos++;
            int nameStart = pos;
            while (pos < tagBody.length() && tagBody.charAt(pos) != '=' && !Character.isWhitespace(tagBody.charAt(pos))) {
                pos++;
            }
            if (pos >= tagBody.length()) break;
            String key = localName(tagBody.substring(nameStart, pos));
            while (pos < tagBody.length() && Character.isWhitespace(tagBody.charAt(pos))) pos++;
            if (pos >= tagBody.length() || tagBody.charAt(pos) != '=') continue;
            pos++;
            while (pos < tagBody.length() && Character.isWhitespace(tagBody.charAt(pos))) pos++;
            if (pos >= tagBody.length()) break;
            char q = tagBody.charAt(pos);
            if (q != '"' && q != '\'') break;
            pos++;
            int valStart = pos;
            int valEnd = tagBody.indexOf(q, valStart);
            if (valEnd < 0) break;
            String val = unescapeXml(tagBody.substring(valStart, valEnd));
            pos = valEnd + 1;
            if (name.equals(key)) return val;
        }
        return fallback;
    }

    static String unescapeXml(String text) {
        if (text == null || text.indexOf('&') < 0) return text;
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c != '&') {
                out.append(c);
                continue;
            }
            int semi = text.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 10) {
                out.append(c);
                continue;
            }
            String entity = text.substring(i + 1, semi);
            if ("amp".equals(entity)) out.append('&');
            else if ("lt".equals(entity)) out.append('<');
            else if ("gt".equals(entity)) out.append('>');
            else if ("quot".equals(entity)) out.append('"');
            else if ("apos".equals(entity)) out.append('\'');
            else if (entity.startsWith("#x") || entity.startsWith("#X")) {
                try {
                    out.append((char) Integer.parseInt(entity.substring(2), 16));
                } catch (NumberFormatException e) {
                    out.append('&').append(entity).append(';');
                }
            } else if (entity.startsWith("#")) {
                try {
                    out.append((char) Integer.parseInt(entity.substring(1), 10));
                } catch (NumberFormatException e) {
                    out.append('&').append(entity).append(';');
                }
            } else {
                out.append('&').append(entity).append(';');
            }
            i = semi;
        }
        return out.toString();
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return 0;
        }
    }
}
