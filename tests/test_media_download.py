#!/usr/bin/env python3
"""Unit tests for media URL helpers, DASH manifest selection, MediaExtractor and EphemeralMedia; no Android SDK needed."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
EXT_SRC = ROOT / "extensions/extension/src/main/java/com/feurstagram/extension"

HARNESS = r'''
package com.feurstagram.extension;

import java.util.*;

public class MediaHarness {
    static final class FakeUser {
        final String username;
        final String id;
        FakeUser(String username, String id) { this.username = username; this.id = id; }
    }

    static final class FakeImage {
        final String url;
        final int width;
        final int height;
        FakeImage(String url, int width, int height) { this.url = url; this.width = width; this.height = height; }
    }

    static final class FakeImageInfo {
        final List<FakeImage> candidates;
        FakeImageInfo(FakeImage... candidates) { this.candidates = Arrays.asList(candidates); }
    }

    static final class FakeVideo {
        final String url;
        final int width;
        final int height;
        FakeVideo(String url, int width, int height) { this.url = url; this.width = width; this.height = height; }
    }

    static final class FakeAudio {
        final String url;
        FakeAudio(String url) { this.url = url; }
    }

    static final class FakeMedia {
        String id;
        FakeUser user;
        List<FakeMedia> carousel;
        FakeImageInfo imageInfo;
        List<FakeVideo> videoVersions;
        String dashManifest;
        Boolean hasAudio;
        FakeAudio audio;
    }

    static final class FakeMessageWrapper {
        final Object inner;
        FakeMessageWrapper(Object inner) { this.inner = inner; }
    }

    static final class FakeDirectItem {
        final String id;
        FakeDirectItem(String id) { this.id = id; }
    }

    static final class FakeSession {
        final String userId;
        FakeSession(String userId) { this.userId = userId; }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkEq(Object actual, Object expected, String msg) {
        if (!Objects.equals(actual, expected)) {
            throw new AssertionError(msg + ": expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) {
        String which = args.length > 0 ? args[0] : "all";
        if ("all".equals(which) || "urls".equals(which)) testUrls();
        if ("all".equals(which) || "dash".equals(which)) testDash();
        if ("all".equals(which) || "extractor".equals(which)) testExtractor();
        if ("all".equals(which) || "ephemeral".equals(which)) testEphemeral();
        System.out.println("OK:" + which);
    }

    static void testUrls() {
        // Strips se= on cdninstagram.com and fbcdn.net without re-encoding signed params.
        String signed = "https://scontent-mad1-1.cdninstagram.com/v/t51.2885-15/img.jpg?stp=dst-jpg_e35_p1080x1080&se=7&oh=00_Af%2B1%3D&oe=68000000";
        String whole = MediaUrls.wholeImageUrl(signed);
        checkEq(whole,
                "https://scontent-mad1-1.cdninstagram.com/v/t51.2885-15/img.jpg?stp=dst-jpg_e35_p1080x1080&oh=00_Af%2B1%3D&oe=68000000",
                "strip se= preserving signed encoding");

        String fbcdn = "https://instagram.fmad3-1.fna.fbcdn.net/v/a.jpg?se=8#frag";
        checkEq(MediaUrls.wholeImageUrl(fbcdn),
                "https://instagram.fmad3-1.fna.fbcdn.net/v/a.jpg#frag",
                "strip sole se= preserving fragment");

        // Non-CDN hosts must stay untouched.
        String other = "https://example.com/photo.jpg?se=7&oh=1";
        checkEq(MediaUrls.wholeImageUrl(other), other, "ignore non-CDN host");

        // Expiry hex parsing (0x68000000 = 1744830464 secs).
        long expectedMs = 0x68000000L * 1000L;
        checkEq(MediaUrls.expiresAtMillis(signed), expectedMs, "oe= hex expiry");
        check(!MediaUrls.isExpired(signed, expectedMs - 1000L), "not expired before oe");
        check(MediaUrls.isExpired(signed, expectedMs), "expired at oe");
        checkEq(MediaUrls.expiresAtMillis("https://scontent.cdninstagram.com/a.jpg?foooe=68000000"), 0L,
                "ignore suffix match foooe=");

        // Filenames and token sanitization.
        checkEq(MediaUrls.safeToken("../bad/user name!!", "fallback"), "bad_user_name", "sanitize token");
        checkEq(MediaUrls.safeToken("...", "fallback"), "fallback", "dots-only fallback");
        checkEq(MediaUrls.shortMediaId("355112233_998877"), "355112233", "strip composite userId");
        checkEq(MediaUrls.fileName("alice.ig", "355112233_998877", 0, 1, 1000L, ".jpg"),
                "alice.ig_355112233.jpg", "single slide filename");
        checkEq(MediaUrls.fileName("alice.ig", "355112233_998877", 2, 5, 1000L, "mp4"),
                "alice.ig_355112233_3.mp4", "carousel slide filename");
    }

    static void testDash() {
        String mpd = "<?xml version=\"1.0\"?>\n"
                + "<MPD><Period>\n"
                + "  <AdaptationSet mimeType=\"video/mp4\">\n"
                + "    <Representation codecs=\"avc1.640028\" width=\"720\" height=\"1280\" bandwidth=\"1500000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/v720.mp4?a=1&amp;b=2</BaseURL>\n"
                + "    </Representation>\n"
                + "    <Representation codecs=\"av01.0.05M.08\" width=\"1080\" height=\"1920\" bandwidth=\"2100000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/v1080_av1.mp4</BaseURL>\n"
                + "    </Representation>\n"
                + "    <Representation codecs=\"hev1.1.6.L120.90\" width=\"1080\" height=\"1920\" bandwidth=\"2400000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/v1080_hevc.mp4</BaseURL>\n"
                + "    </Representation>\n"
                + "    <Representation codecs=\"avc1.640032\" width=\"1080\" height=\"1920\" bandwidth=\"2200000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/v1080_h264.mp4?k=1&amp;s=2</BaseURL>\n"
                + "    </Representation>\n"
                + "  </AdaptationSet>\n"
                + "  <AdaptationSet mimeType=\"audio/mp4\">\n"
                + "    <Representation codecs=\"mp4a.40.5\" bandwidth=\"64000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/a_heaac.m4a</BaseURL>\n"
                + "    </Representation>\n"
                + "    <Representation codecs=\"mp4a.40.2\" bandwidth=\"128000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/a_aaclc.m4a?x=1&amp;y=2</BaseURL>\n"
                + "    </Representation>\n"
                + "  </AdaptationSet>\n"
                + "</Period><Period>\n"
                + "  <AdaptationSet mimeType=\"video/mp4\">\n"
                + "    <Representation codecs=\"avc1.640033\" width=\"2160\" height=\"3840\" bandwidth=\"9000000\">\n"
                + "      <BaseURL>https://scontent.cdninstagram.com/second_period.mp4</BaseURL>\n"
                + "    </Representation>\n"
                + "  </AdaptationSet>\n"
                + "</Period></MPD>";

        // H.264 wins tie at 1080p over HEVC/AV1, AAC-LC wins over HE-AAC, second Period ignored, &amp; unescaped.
        DashManifest.Selection sel = DashManifest.selectBest(mpd, 35, true);
        check(sel != null, "selection non-null");
        checkEq(sel.videoUrl, "https://scontent.cdninstagram.com/v1080_h264.mp4?k=1&s=2", "h264 1080p chosen");
        checkEq(sel.audioUrl, "https://scontent.cdninstagram.com/a_aaclc.m4a?x=1&y=2", "aac-lc chosen");
        checkEq(sel.shortSide, 1080, "shortSide 1080");

        // AV1-only 1080p vs H.264 720p: API 33 skips AV1, API 34 picks AV1.
        String av1Mpd = "<MPD><Period>"
                + "<AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation codecs=\"avc1.64001f\" width=\"720\" height=\"1280\" bandwidth=\"1000\"><BaseURL>https://cdn.cdninstagram.com/720.mp4</BaseURL></Representation>"
                + "<Representation codecs=\"av01.0.05M.08\" width=\"1080\" height=\"1920\" bandwidth=\"2000\"><BaseURL>https://cdn.cdninstagram.com/1080_av1.mp4</BaseURL></Representation>"
                + "</AdaptationSet>"
                + "<AdaptationSet mimeType=\"audio/mp4\" codecs=\"mp4a.40.2\">"
                + "<Representation bandwidth=\"96000\"><BaseURL>https://cdn.cdninstagram.com/a.m4a</BaseURL></Representation>"
                + "</AdaptationSet></Period></MPD>";
        checkEq(DashManifest.selectBest(av1Mpd, 33, true).videoUrl, "https://cdn.cdninstagram.com/720.mp4", "API 33 skips AV1");
        checkEq(DashManifest.selectBest(av1Mpd, 34, true).videoUrl, "https://cdn.cdninstagram.com/1080_av1.mp4", "API 34 picks AV1");

        // Missing audio when expectAudio=true returns null; silent video (expectAudio=false) succeeds.
        String videoOnly = "<MPD><Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation codecs=\"avc1.640028\" width=\"1080\" height=\"1920\" bandwidth=\"2000\">"
                + "<BaseURL>https://cdn.cdninstagram.com/silent.mp4</BaseURL></Representation>"
                + "</AdaptationSet></Period></MPD>";
        checkEq(DashManifest.selectBest(videoOnly, 35, true), null, "expectAudio rejects video-only");
        DashManifest.Selection silent = DashManifest.selectBest(videoOnly, 35, false);
        check(silent != null && silent.audioUrl == null, "silent video allowed when expectAudio=false");
    }

    static void testExtractor() {
        // 1. Carousel with slide 0 = photo (strips se=), slide 1 = video (DASH 1080p > prog 720p).
        FakeMedia slide0 = new FakeMedia();
        slide0.id = "111_99";
        slide0.imageInfo = new FakeImageInfo(
                new FakeImage("https://scontent.cdninstagram.com/small.jpg?se=7", 640, 640),
                new FakeImage("https://scontent.cdninstagram.com/big.jpg?stp=x&se=7&oh=abc", 1440, 1800)
        );

        FakeMedia slide1 = new FakeMedia();
        slide1.id = "222_99";
        slide1.videoVersions = Arrays.asList(
                new FakeVideo("https://scontent.cdninstagram.com/v480.mp4", 480, 854),
                new FakeVideo("https://scontent.cdninstagram.com/v720.mp4", 720, 1280)
        );
        slide1.hasAudio = Boolean.TRUE;
        slide1.dashManifest = "<MPD><Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation codecs=\"avc1.640028\" width=\"1080\" height=\"1920\" bandwidth=\"3000\">"
                + "<BaseURL>https://scontent.cdninstagram.com/v1080.mp4</BaseURL></Representation></AdaptationSet>"
                + "<AdaptationSet mimeType=\"audio/mp4\"><Representation codecs=\"mp4a.40.2\" bandwidth=\"128000\">"
                + "<BaseURL>https://scontent.cdninstagram.com/a128.m4a</BaseURL></Representation></AdaptationSet></Period></MPD>";

        FakeMedia root = new FakeMedia();
        root.id = "root_99";
        root.user = new FakeUser("photographer", "99");
        root.carousel = Arrays.asList(slide0, slide1);

        List<MediaExtractor.MediaItem> all = MediaExtractor.extractAll(root, 35);
        checkEq(all.size(), 2, "carousel size");
        checkEq(all.get(0).kind, MediaExtractor.Kind.IMAGE, "slide 0 image");
        checkEq(all.get(0).primaryUrl, "https://scontent.cdninstagram.com/big.jpg?stp=x&oh=abc", "slide 0 whole image");
        checkEq(all.get(0).username, "photographer", "inherited username");
        checkEq(all.get(0).slideIndex, 0, "slide 0 index");
        checkEq(all.get(0).totalSlides, 2, "slide 0 total");

        checkEq(all.get(1).kind, MediaExtractor.Kind.VIDEO, "slide 1 video");
        checkEq(all.get(1).primaryUrl, "https://scontent.cdninstagram.com/v1080.mp4", "slide 1 DASH 1080p");
        checkEq(all.get(1).audioUrl, "https://scontent.cdninstagram.com/a128.m4a", "slide 1 DASH audio");
        checkEq(all.get(1).fallbackUrl, "https://scontent.cdninstagram.com/v720.mp4", "slide 1 prog fallback");

        // extractAt clamps out-of-range indices safely.
        checkEq(MediaExtractor.extractAt(root, 99, 35).mediaId, "222_99", "extractAt clamp high");
        checkEq(MediaExtractor.extractAt(root, -5, 35).mediaId, "111_99", "extractAt clamp low");

        // 2. Progressive fallback when DASH is not sharper than progressive (both 720p).
        FakeMedia progOnly = new FakeMedia();
        progOnly.id = "333_99";
        progOnly.videoVersions = Collections.singletonList(new FakeVideo("https://scontent.cdninstagram.com/prog720.mp4", 720, 1280));
        progOnly.dashManifest = "<MPD><Period><AdaptationSet mimeType=\"video/mp4\">"
                + "<Representation codecs=\"avc1.64001f\" width=\"720\" height=\"1280\" bandwidth=\"1500\">"
                + "<BaseURL>https://scontent.cdninstagram.com/dash720.mp4</BaseURL></Representation></AdaptationSet>"
                + "<AdaptationSet mimeType=\"audio/mp4\"><Representation codecs=\"mp4a.40.2\" bandwidth=\"96000\">"
                + "<BaseURL>https://scontent.cdninstagram.com/a.m4a</BaseURL></Representation></AdaptationSet></Period></MPD>";
        MediaExtractor.MediaItem pItem = MediaExtractor.extractAt(progOnly, 0, 35);
        checkEq(pItem.primaryUrl, "https://scontent.cdninstagram.com/prog720.mp4", "keep progressive when equal res");
        checkEq(pItem.audioUrl, null, "no mux needed for progressive");

        // 3. Voice note extraction & BFS findMedia.
        FakeMedia voice = new FakeMedia();
        voice.id = "voice_1";
        voice.audio = new FakeAudio("https://scontent.cdninstagram.com/voice.m4a");
        MediaExtractor.MediaItem audioItem = MediaExtractor.extractVoiceAudio(voice, "dm");
        check(audioItem != null && audioItem.kind == MediaExtractor.Kind.AUDIO, "voice note kind");
        checkEq(audioItem.primaryUrl, "https://scontent.cdninstagram.com/voice.m4a", "voice note url");
        checkEq(audioItem.username, "dm", "voice note fallback username");

        FakeMessageWrapper wrapped = new FakeMessageWrapper(new FakeMessageWrapper(slide0));
        check(MediaExtractor.findMedia(wrapped) == slide0, "findMedia BFS finds nested Media");
    }

    static void testEphemeral() {
        long now = 1_750_000_000_000L;
        long futureSecs = (now / 1000L) + 3600L;
        long pastSecs = (now / 1000L) - 3600L;

        // Pure mode resolution.
        checkEq(EphemeralMedia.resolveRecordedMode("once", true, ""), "once", "record once");
        checkEq(EphemeralMedia.resolveRecordedMode("permanent", false, "once"), "once", "cache reload preserves once");
        checkEq(EphemeralMedia.resolveRecordedMode("permanent", true, ""), "keep_in_chat", "server permanent -> keep_in_chat");
        checkEq(EphemeralMedia.resolveRecordedMode("replayable", false, "permanent"), "replayable", "upgrade stale permanent");

        // Pure view_mode conversion.
        checkEq(EphemeralMedia.computeViewMode(futureSecs, "once", true, now), "permanent", "unexpired once -> permanent");
        checkEq(EphemeralMedia.computeViewMode(futureSecs, "replayable", true, now), "permanent", "unexpired replayable -> permanent");
        checkEq(EphemeralMedia.computeViewMode(pastSecs, "once", true, now), "once", "expired once untouched");
        checkEq(EphemeralMedia.computeViewMode(futureSecs, "once", false, now), "once", "toggle off untouched");

        // Pruning logic (> 48h past expiry).
        check(!EphemeralMedia.isPrunableEntry(String.valueOf(now / 1000L - 3600L), now / 1000L), "1h old kept");
        check(EphemeralMedia.isPrunableEntry(String.valueOf(now / 1000L - 49L * 3600L), now / 1000L), "49h old pruned");
        check(!EphemeralMedia.isPrunableEntry("not_a_number", now / 1000L), "invalid key ignored");

        // End-to-end runtime hooks with stubbed SharedPreferences.
        Config.keepEphemeral = true;
        Object serverParser = new Object();
        Object cacheParser = new Object();
        EphemeralMedia.markServerParser(serverParser);
        long liveExpiry = (System.currentTimeMillis() / 1000L) + 7200L;

        // First parse from server: "once" -> "permanent" and records "once".
        checkEq(EphemeralMedia.transformViewMode(liveExpiry, "once", serverParser), "permanent", "runtime once -> permanent");
        // Subsequent reload from Instagram's local cache sees "permanent" but keeps recorded "once".
        checkEq(EphemeralMedia.transformViewMode(liveExpiry, "permanent", cacheParser), "permanent", "cache reload permanent");
        android.content.SharedPreferences modes = Config.getAppContext().getSharedPreferences("feurstagram_ephemeral_modes", 0);
        checkEq(modes.getString(String.valueOf(liveExpiry), ""), "once", "persisted original mode stays once");

        // Genuine server "permanent" (Keep in chat) is recorded as "keep_in_chat", not labeled ephemeral.
        long permExpiry = liveExpiry + 10L;
        EphemeralMedia.transformViewMode(permExpiry, "permanent", serverParser);
        checkEq(modes.getString(String.valueOf(permExpiry), ""), "keep_in_chat", "genuine permanent recorded keep_in_chat");

        // Receipt suppression + local seen tracking.
        FakeSession session = new FakeSession("u_42");
        FakeUser viewer = new FakeUser("me", "u_42");
        FakeDirectItem item = new FakeDirectItem("item_999");
        check(!EphemeralMedia.wasLocallyViewed(item, viewer), "not viewed initially");
        check(EphemeralMedia.shouldSuppressReceipt(session, item), "suppress receipt when keepEphemeral on");
        check(EphemeralMedia.wasLocallyViewed(item, viewer), "marked locally viewed after suppression");

        Config.keepEphemeral = false;
        check(!EphemeralMedia.shouldSuppressReceipt(session, item), "allow receipt when keepEphemeral off");
        check(!EphemeralMedia.wasLocallyViewed(item, viewer), "wasLocallyViewed false when keepEphemeral off");
    }
}
'''

STUBS = {
    "android/content/SharedPreferences.java": r'''
package android.content;
import java.util.*;
public interface SharedPreferences {
    String getString(String key, String defValue);
    boolean getBoolean(String key, boolean defValue);
    boolean contains(String key);
    Map<String, ?> getAll();
    Editor edit();
    interface Editor {
        Editor putString(String key, String value);
        Editor putBoolean(String key, boolean value);
        Editor remove(String key);
        void apply();
    }
}
''',
    "android/content/res/Configuration.java": r'''
package android.content.res;
public class Configuration {
    public static final int UI_MODE_NIGHT_MASK = 0x30;
    public static final int UI_MODE_NIGHT_NO = 0x10;
    public int uiMode;
}
''',
    "android/content/res/Resources.java": r'''
package android.content.res;
public class Resources {
    public Configuration getConfiguration() { return new Configuration(); }
}
''',
    "android/content/Context.java": r'''
package android.content;
import android.content.res.Resources;
import java.util.*;
public class Context {
    public static final int MODE_PRIVATE = 0;
    private final Map<String, MemPrefs> stores = new HashMap<>();
    public Resources getResources() { return new Resources(); }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return stores.computeIfAbsent(name, k -> new MemPrefs());
    }
    static final class MemPrefs implements SharedPreferences {
        final Map<String, Object> data = new HashMap<>();
        public String getString(String k, String d) { Object v = data.get(k); return v instanceof String ? (String) v : d; }
        public boolean getBoolean(String k, boolean d) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : d; }
        public boolean contains(String k) { return data.containsKey(k); }
        public Map<String, ?> getAll() { return new HashMap<>(data); }
        public Editor edit() {
            return new Editor() {
                final Map<String, Object> puts = new HashMap<>();
                final Set<String> removes = new HashSet<>();
                public Editor putString(String k, String v) { puts.put(k, v); return this; }
                public Editor putBoolean(String k, boolean v) { puts.put(k, v); return this; }
                public Editor remove(String k) { removes.add(k); return this; }
                public void apply() { for (String k : removes) data.remove(k); data.putAll(puts); }
            };
        }
    }
}
''',
    "android/text/format/DateUtils.java": r'''
package android.text.format;
import android.content.Context;
public class DateUtils {
    public static final int FORMAT_SHOW_DATE = 1;
    public static final int FORMAT_SHOW_TIME = 2;
    public static final int FORMAT_ABBREV_MONTH = 4;
    public static String formatDateTime(Context c, long millis, int flags) { return String.valueOf(millis); }
}
''',
    "android/util/TypedValue.java": r'''
package android.util;
public class TypedValue { public static final int COMPLEX_UNIT_SP = 2; }
''',
    "android/view/View.java": r'''
package android.view;
import android.content.Context;
public class View {
    public static final int VISIBLE = 0;
    public static final int GONE = 8;
    public View(Context c) {}
    public Context getContext() { return null; }
    public int getId() { return 0; }
    public int getLeft() { return 0; }
    public Object getParent() { return null; }
    public View findViewById(int id) { return null; }
    public void setVisibility(int v) {}
    public void setPadding(int l, int t, int r, int b) {}
    public ViewGroup.LayoutParams getLayoutParams() { return null; }
    public void setLayoutParams(ViewGroup.LayoutParams lp) {}
    public boolean post(Runnable r) { r.run(); return true; }
}
''',
    "android/view/ViewGroup.java": r'''
package android.view;
import android.content.Context;
public class ViewGroup extends View {
    public ViewGroup(Context c) { super(c); }
    public int getChildCount() { return 0; }
    public View getChildAt(int i) { return null; }
    public int indexOfChild(View v) { return 0; }
    public void addView(View v, int idx, LayoutParams lp) {}
    public static class LayoutParams {
        public static final int WRAP_CONTENT = -2;
        public LayoutParams(int w, int h) {}
    }
    public static class MarginLayoutParams extends LayoutParams {
        public MarginLayoutParams(int w, int h) { super(w, h); }
        public void setMarginStart(int start) {}
    }
}
''',
    "android/widget/TextView.java": r'''
package android.widget;
import android.content.Context;
import android.view.View;
public class TextView extends View {
    public TextView(Context c) { super(c); }
    public void setText(CharSequence s) {}
    public void setTextSize(int unit, float size) {}
    public void setTextColor(int color) {}
}
''',
    "com/feurstagram/extension/Config.java": r'''
package com.feurstagram.extension;
import android.content.Context;
class Config {
    static boolean keepEphemeral = false;
    static final Context APP = new Context();
    static Context getAppContext() { return APP; }
    static boolean getBlocked(String key, boolean def) {
        if ("ghost_keep_ephemeral".equals(key)) return keepEphemeral;
        return def;
    }
}
''',
    "com/feurstagram/extension/Hiders.java": r'''
package com.feurstagram.extension;
import android.content.Context;
class Hiders { static int resolveId(Context c, String name) { return 0; } }
''',
    "com/feurstagram/extension/Settings.java": r'''
package com.feurstagram.extension;
import android.content.Context;
class Settings {
    static final int ON_SURFACE_VARIANT = 0xFFABABAB;
    static int dp(Context c, float v) { return (int) v; }
}
''',
}


class MediaDownloadTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.build = Path(cls.tmp.name)

        for rel, content in STUBS.items():
            dest = cls.build / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_text(content, encoding="utf-8")

        pkg_dir = cls.build / "com/feurstagram/extension"
        pkg_dir.mkdir(parents=True, exist_ok=True)

        for name in ("MediaUrls.java", "DashManifest.java", "Ghost.java"):
            (pkg_dir / name).write_text((EXT_SRC / name).read_text(encoding="utf-8"), encoding="utf-8")

        extractor = (EXT_SRC / "MediaExtractor.java").read_text(encoding="utf-8")
        replacements = {
            "static boolean isMedia(Object obj) { return false; }":
                "static boolean isMedia(Object obj) { return obj instanceof MediaHarness.FakeMedia; }",
            "static List<?> rawCarousel(Object media) { return null; }":
                "static List<?> rawCarousel(Object media) { return ((MediaHarness.FakeMedia) media).carousel; }",
            "static Object rawImageInfo(Object media) { return null; }":
                "static Object rawImageInfo(Object media) { return ((MediaHarness.FakeMedia) media).imageInfo; }",
            "static List<?> rawVideoVersions(Object media) { return null; }":
                "static List<?> rawVideoVersions(Object media) { return ((MediaHarness.FakeMedia) media).videoVersions; }",
            "static String rawDashManifest(Object media) { return null; }":
                "static String rawDashManifest(Object media) { return ((MediaHarness.FakeMedia) media).dashManifest; }",
            "static Boolean rawHasAudio(Object media) { return null; }":
                "static Boolean rawHasAudio(Object media) { return ((MediaHarness.FakeMedia) media).hasAudio; }",
            "static Object rawAudio(Object media) { return null; }":
                "static Object rawAudio(Object media) { return ((MediaHarness.FakeMedia) media).audio; }",
            "static String rawMediaId(Object media) { return null; }":
                "static String rawMediaId(Object media) { return ((MediaHarness.FakeMedia) media).id; }",
            "static Object rawUser(Object media) { return null; }":
                "static Object rawUser(Object media) { return ((MediaHarness.FakeMedia) media).user; }",
            "static List<?> imageCandidates(Object imageInfo) { return null; }":
                "static List<?> imageCandidates(Object imageInfo) { return ((MediaHarness.FakeImageInfo) imageInfo).candidates; }",
            "static String imageUrl(Object extendedImageUrl) { return null; }":
                "static String imageUrl(Object extendedImageUrl) { return ((MediaHarness.FakeImage) extendedImageUrl).url; }",
            "static int imageWidth(Object extendedImageUrl) { return 0; }":
                "static int imageWidth(Object extendedImageUrl) { return ((MediaHarness.FakeImage) extendedImageUrl).width; }",
            "static int imageHeight(Object extendedImageUrl) { return 0; }":
                "static int imageHeight(Object extendedImageUrl) { return ((MediaHarness.FakeImage) extendedImageUrl).height; }",
            "static String videoUrl(Object videoVersion) { return null; }":
                "static String videoUrl(Object videoVersion) { return ((MediaHarness.FakeVideo) videoVersion).url; }",
            "static int videoWidth(Object videoVersion) { return 0; }":
                "static int videoWidth(Object videoVersion) { return ((MediaHarness.FakeVideo) videoVersion).width; }",
            "static int videoHeight(Object videoVersion) { return 0; }":
                "static int videoHeight(Object videoVersion) { return ((MediaHarness.FakeVideo) videoVersion).height; }",
            "static String audioUrl(Object audioIntf) { return null; }":
                "static String audioUrl(Object audioIntf) { return ((MediaHarness.FakeAudio) audioIntf).url; }",
            "static String usernameOf(Object user) { return null; }":
                "static String usernameOf(Object user) { return ((MediaHarness.FakeUser) user).username; }",
            "static String userIdOf(Object user) { return null; }":
                "static String userIdOf(Object user) { return ((MediaHarness.FakeUser) user).id; }",
        }
        for old, new in replacements.items():
            assert old in extractor, f"Missing stub in MediaExtractor.java: {old}"
            extractor = extractor.replace(old, new)
        (pkg_dir / "MediaExtractor.java").write_text(extractor, encoding="utf-8")

        ephemeral = (EXT_SRC / "EphemeralMedia.java").read_text(encoding="utf-8")
        eph_replacements = {
            "static String directItemId(Object directItem) { return null; }":
                "static String directItemId(Object directItem) { return ((MediaHarness.FakeDirectItem) directItem).id; }",
            "static String sessionUserId(Object userSession) { return null; }":
                "static String sessionUserId(Object userSession) { return ((MediaHarness.FakeSession) userSession).userId; }",
        }
        for old, new in eph_replacements.items():
            assert old in ephemeral, f"Missing stub in EphemeralMedia.java: {old}"
            ephemeral = ephemeral.replace(old, new)
        (pkg_dir / "EphemeralMedia.java").write_text(ephemeral, encoding="utf-8")

        (pkg_dir / "MediaHarness.java").write_text(HARNESS, encoding="utf-8")

        java_home = os.environ.get("JAVA_HOME")
        cls.java = str(Path(java_home) / "bin/java") if java_home and (Path(java_home) / "bin/java").exists() else shutil.which("java")
        javac = str(Path(java_home) / "bin/javac") if java_home and (Path(java_home) / "bin/javac").exists() else shutil.which("javac")
        sources = [str(p) for p in cls.build.rglob("*.java")]
        subprocess.run([javac, "-encoding", "UTF-8", "-d", str(cls.build), *sources], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_case(self, name):
        result = subprocess.run(
            [self.java, "-cp", str(self.build), "com.feurstagram.extension.MediaHarness", name],
            text=True, capture_output=True, check=True,
        )
        self.assertIn(f"OK:{name}", result.stdout)

    def test_media_urls(self):
        self.run_case("urls")

    def test_dash_manifest(self):
        self.run_case("dash")

    def test_media_extractor(self):
        self.run_case("extractor")

    def test_ephemeral_media(self):
        self.run_case("ephemeral")


if __name__ == "__main__":
    unittest.main()
