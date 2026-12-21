package com.feurstagram.extension;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.SparseIntArray;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Runtime theme engine for FeurStagram (switchable colour presets unified in
 * one APK). Coordinates all four of Instagram's UI colour pipelines without ever
 * altering photo, video, story or camera pixels:
 *
 * <ol>
 *   <li>Android {@link Resources.Theme} overlays injected by {@code ThemeResourcesPatch}
 *       and applied via Instagram's style manager ({@code applyTheme}, {@code applyDarkTheme},
 *       {@code applyLightTheme}) plus modular option overlays for active icons,
 *       notification badges, and Like hearts.</li>
 *   <li>Direct {@code Context.getColor(int)} / {@code Resources.getColor(int)} lookups
 *       remapped in O(1) through a pre-resolved {@link SparseIntArray} of Prism base
 *       colour IDs (leaving media-overlay whites/blacks and error reds untouched).</li>
 *   <li>Jetpack Compose {@code BasePrismColors} / {@code BasePrismColorsV2} static
 *       {@code long} colour tokens patched at class initialisation.</li>
 *   <li>Direct Messages chrome ({@code DirectDarkMode} / {@code DirectLightMode}),
 *       composer accent &amp; optional default outgoing DM bubble gradients (never
 *       overriding custom per-chat themes), optional Story ring gradients (keeping
 *       Close Friends green intact), system bars, and FeurStagram's own {@link Settings} UI.</li>
 * </ol>
 *
 * Every palette is calibrated against WCAG 2.1 contrast ratios in Dark, Vivid Dark,
 * AMOLED Dark, and Light modes.
 */
public final class Themes {

    public static final String PRESET_DEFAULT = "default";
    public static final String PRESET_AMOLED  = "amoled";
    public static final String PRESET_PURPLE  = "purple";
    public static final String PRESET_GOLD    = "gold";
    public static final String PRESET_PINK    = "pink";
    public static final String PRESET_GREEN   = "green";
    public static final String PRESET_BLUE    = "blue";
    public static final String PRESET_RED     = "red";

    /** Surface & accent tokens for one theme variant (Dark, Vivid, AMOLED, or Light). */
    public static final class Palette {
        public final int bgPrimary;
        public final int bgElevated;
        public final int bgSecondary;
        public final int bgContainerHigh;
        public final int textPrimary;
        public final int textSecondary;
        public final int accentFill;
        public final int onAccent;
        public final int accentText;
        /** Accent variant guaranteed >= 4.9:1 against pure white (#FFFFFF) text/icons. */
        public final int accentSafeWhite;
        public final int divider;
        public final int outline;

        Palette(int bgPrimary, int bgElevated, int bgSecondary, int bgContainerHigh,
                int textPrimary, int textSecondary, int accentFill, int onAccent,
                int accentText, int accentSafeWhite, int divider, int outline) {
            this.bgPrimary = bgPrimary;
            this.bgElevated = bgElevated;
            this.bgSecondary = bgSecondary;
            this.bgContainerHigh = bgContainerHigh;
            this.textPrimary = textPrimary;
            this.textSecondary = textSecondary;
            this.accentFill = accentFill;
            this.onAccent = onAccent;
            this.accentText = accentText;
            this.accentSafeWhite = accentSafeWhite;
            this.divider = divider;
            this.outline = outline;
        }

        /** Pure #000000 OLED surface variant preserving this palette's accents and text. */
        Palette withAmoledSurfaces() {
            return new Palette(
                    0xFF000000, 0xFF0D0D0D, 0xFF1A1A1A, 0xFF282828,
                    textPrimary, textSecondary, accentFill, onAccent,
                    accentText, accentSafeWhite, 0xFF222222, 0xFF5C5C5C);
        }
    }

    /** Complete theme definition: metadata, Dark/Vivid/Light palettes, DM bubbles, heart & story ring. */
    public static final class Preset {
        public final String id;
        public final String label;
        public final String description;
        public final int swatchSurface;
        public final int swatchAccent;
        public final Palette dark;
        public final Palette vividDark;
        public final Palette light;
        /** Outgoing DM bubble gradient endpoints (both >= 4.9:1 vs #FFFFFF text). */
        public final int dmBubbleStart;
        public final int dmBubbleEnd;
        /** Vibrant Like heart tint in Dark and Light modes. */
        public final int heartDark;
        public final int heartLight;
        /** 3-stop gradient for unseen default Story rings (Close Friends stays green). */
        public final int[] storyRing;

        Preset(String id, String label, String description, int swatchSurface, int swatchAccent,
               Palette dark, Palette vividDark, Palette light,
               int dmBubbleStart, int dmBubbleEnd,
               int heartDark, int heartLight, int[] storyRing) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.swatchSurface = swatchSurface;
            this.swatchAccent = swatchAccent;
            this.dark = dark;
            this.vividDark = vividDark;
            this.light = light;
            this.dmBubbleStart = dmBubbleStart;
            this.dmBubbleEnd = dmBubbleEnd;
            this.heartDark = heartDark;
            this.heartLight = heartLight;
            this.storyRing = storyRing;
        }
    }

    // Must stay 1:1 with ThemePaletteSpec.kt (verified by tests/test_themes.py).
    public static final Preset[] PRESETS = {
            new Preset(
                    PRESET_DEFAULT, "Default", "Stock Instagram colours",
                    0xFF0C1014, 0xFF4A5DF9,
                    new Palette(
                            0xFF0E0E0E, 0xFF1B1B1B, 0xFF262626, 0xFF3A3A3A,
                            0xFFF4F4F4, 0xFFABABAB, 0xFFFFFFFF, 0xFF101010,
                            0xFF85A1FF, 0xFF4A5DF9, 0xFF2A2A2A, 0xFF757575),
                    new Palette(
                            0xFF0E0E0E, 0xFF1B1B1B, 0xFF262626, 0xFF3A3A3A,
                            0xFFF4F4F4, 0xFFABABAB, 0xFFFFFFFF, 0xFF101010,
                            0xFF85A1FF, 0xFF4A5DF9, 0xFF2A2A2A, 0xFF757575),
                    new Palette(
                            0xFFFFFFFF, 0xFFF5F5F5, 0xFFEBEBEB, 0xFFD9D9D9,
                            0xFF0F0F0F, 0xFF525252, 0xFF171717, 0xFFFFFFFF,
                            0xFF3143E3, 0xFF3143E3, 0xFFE0E0E0, 0xFF757575),
                    0xFF4A5DF9, 0xFF7638FA,
                    0xFFFF3040, 0xFFFF3040,
                    new int[]{0xFFFFD600, 0xFFFF0169, 0xFFD300C5}),
            new Preset(
                    PRESET_AMOLED, "AMOLED Black", "Pure OLED black and crisp monochrome",
                    0xFF000000, 0xFFFFFFFF,
                    new Palette(
                            0xFF000000, 0xFF121212, 0xFF1E1E1E, 0xFF2E2E2E,
                            0xFFF5F5F5, 0xFFA3A3A3, 0xFFFFFFFF, 0xFF0A0A0A,
                            0xFFE5E5E5, 0xFF333333, 0xFF242424, 0xFF666666),
                    new Palette(
                            0xFF000000, 0xFF121212, 0xFF1E1E1E, 0xFF2E2E2E,
                            0xFFF5F5F5, 0xFFA3A3A3, 0xFFFFFFFF, 0xFF0A0A0A,
                            0xFFE5E5E5, 0xFF333333, 0xFF242424, 0xFF666666),
                    new Palette(
                            0xFFFFFFFF, 0xFFF5F5F5, 0xFFEBEBEB, 0xFFDADADA,
                            0xFF0F0F0F, 0xFF525252, 0xFF171717, 0xFFFFFFFF,
                            0xFF262626, 0xFF171717, 0xFFE0E0E0, 0xFF737373),
                    0xFF2A2A2A, 0xFF3D3D3D,
                    0xFFFFFFFF, 0xFF171717,
                    new int[]{0xFFFFFFFF, 0xFFBDBDBD, 0xFF757575}),
            new Preset(
                    PRESET_PURPLE, "Purple", "Deep violet surfaces with royal purple accents",
                    0xFF0D0914, 0xFF7C3AED,
                    new Palette(
                            0xFF0D0914, 0xFF171124, 0xFF231A35, 0xFF34274E,
                            0xFFF5F2FA, 0xFFB0A3C8, 0xFF7C3AED, 0xFFFFFFFF,
                            0xFFC4B5FD, 0xFF7C3AED, 0xFF2E2244, 0xFF756496),
                    new Palette(
                            0xFF190E2E, 0xFF251545, 0xFF341E5E, 0xFF462A7D,
                            0xFFF7F3FF, 0xFFC4B5E3, 0xFF7C3AED, 0xFFFFFFFF,
                            0xFFC4B5FD, 0xFF7C3AED, 0xFF3F2670, 0xFF8C78B8),
                    new Palette(
                            0xFFFCFAFF, 0xFFF4EFFC, 0xFFEAE1F9, 0xFFD9C9F3,
                            0xFF140D24, 0xFF584B73, 0xFF6D28D9, 0xFFFFFFFF,
                            0xFF5B21B6, 0xFF6D28D9, 0xFFE4D8F6, 0xFF7C6B9E),
                    0xFF5B21B6, 0xFF7C3AED,
                    0xFFA78BFA, 0xFF6D28D9,
                    new int[]{0xFFDDD6FE, 0xFFA78BFA, 0xFF7C3AED}),
            new Preset(
                    PRESET_GOLD, "Gold", "Obsidian amber with warm gold highlights",
                    0xFF0F0C06, 0xFFE5B84B,
                    new Palette(
                            0xFF0F0C06, 0xFF1B160C, 0xFF282011, 0xFF3A2F19,
                            0xFFFAF6EC, 0xFFBFB293, 0xFFE5B84B, 0xFF141005,
                            0xFFF3CE73, 0xFF8A6108, 0xFF332915, 0xFF857452),
                    new Palette(
                            0xFF1E1606, 0xFF2D210A, 0xFF3E2E0E, 0xFF523D14,
                            0xFFFFF9EB, 0xFFD4C398, 0xFFE5B84B, 0xFF141005,
                            0xFFF7D87C, 0xFF8A6108, 0xFF4A3712, 0xFF9C8657),
                    new Palette(
                            0xFFFFFDF8, 0xFFF8F2E4, 0xFFEFE5CE, 0xFFE2D2AE,
                            0xFF1A1408, 0xFF635538, 0xFFE5B84B, 0xFF141005,
                            0xFF8A6108, 0xFF8A6108, 0xFFE9DDC2, 0xFF8C7A56),
                    0xFF7D5305, 0xFF916207,
                    0xFFF2C14E, 0xFFB47B09,
                    new int[]{0xFFFFE599, 0xFFE5B84B, 0xFFB8860B}),
            new Preset(
                    PRESET_PINK, "Pink", "Rose noir surfaces with vibrant rose accents",
                    0xFF12080D, 0xFFD61F69,
                    new Palette(
                            0xFF12080D, 0xFF1F1018, 0xFF2D1723, 0xFF422234,
                            0xFFFAF2F6, 0xFFC6A3B5, 0xFFD61F69, 0xFFFFFFFF,
                            0xFFF9A8D4, 0xFFD61F69, 0xFF391D2C, 0xFF8C5E76),
                    new Palette(
                            0xFF240A17, 0xFF361023, 0xFF4A1631, 0xFF611F41,
                            0xFFFFF3F8, 0xFFDBAEC4, 0xFFD61F69, 0xFFFFFFFF,
                            0xFFFBB6D9, 0xFFD61F69, 0xFF571B3A, 0xFFA66E8B),
                    new Palette(
                            0xFFFFF9FC, 0xFFFCEEF5, 0xFFF7E0EC, 0xFFEECCE0,
                            0xFF210B16, 0xFF6E465A, 0xFFBE185D, 0xFFFFFFFF,
                            0xFF9D174D, 0xFFBE185D, 0xFFF3D5E5, 0xFF9A6881),
                    0xFF9D174D, 0xFFC81E63,
                    0xFFF43F8E, 0xFFBE185D,
                    new int[]{0xFFFBCFE8, 0xFFF472B6, 0xFFD61F69}),
            new Preset(
                    PRESET_GREEN, "Green", "Deep forest surfaces with crisp emerald accents",
                    0xFF07110C, 0xFF10B981,
                    new Palette(
                            0xFF07110C, 0xFF101F17, 0xFF192E23, 0xFF254233,
                            0xFFF1F8F4, 0xFF9EC0AE, 0xFF10B981, 0xFF041710,
                            0xFF6EE7B7, 0xFF047857, 0xFF1F382B, 0xFF5C826E),
                    new Palette(
                            0xFF082014, 0xFF0D2C1D, 0xFF16422C, 0xFF1F573B,
                            0xFFF0FBF5, 0xFFA7D4BC, 0xFF10B981, 0xFF041710,
                            0xFF7CF0C2, 0xFF047857, 0xFF1C4F35, 0xFF6A9980),
                    new Palette(
                            0xFFF8FDFB, 0xFFECF7F1, 0xFFDCEEE5, 0xFFC5E3D4,
                            0xFF081C13, 0xFF3E6352, 0xFF047857, 0xFFFFFFFF,
                            0xFF065F46, 0xFF047857, 0xFFD3E9DE, 0xFF5F8A76),
                    0xFF065F46, 0xFF047857,
                    0xFF22D38B, 0xFF047857,
                    new int[]{0xFFA7F3D0, 0xFF34D399, 0xFF059669}),
            new Preset(
                    PRESET_BLUE, "Ocean Blue", "Midnight navy with bright sky-blue accents",
                    0xFF070E17, 0xFF38BDF8,
                    new Palette(
                            0xFF070E17, 0xFF101B29, 0xFF18283C, 0xFF243A55,
                            0xFFF0F6FC, 0xFF9BB3CC, 0xFF38BDF8, 0xFF051521,
                            0xFF7DD3FC, 0xFF0369A1, 0xFF1F324A, 0xFF5D7A99),
                    new Palette(
                            0xFF08182B, 0xFF0F2642, 0xFF17365C, 0xFF204878,
                            0xFFF0F7FF, 0xFFA6C4E3, 0xFF38BDF8, 0xFF051521,
                            0xFF8AD8FD, 0xFF0369A1, 0xFF1D416B, 0xFF6C8EB3),
                    new Palette(
                            0xFFF8FBFF, 0xFFECF4FC, 0xFFDCEAF8, 0xFFC6DCF3,
                            0xFF081624, 0xFF415A73, 0xFF0369A1, 0xFFFFFFFF,
                            0xFF075985, 0xFF0369A1, 0xFFD3E4F5, 0xFF627E99),
                    0xFF075985, 0xFF0369A1,
                    0xFF38BDF8, 0xFF0369A1,
                    new int[]{0xFFBAE6FD, 0xFF38BDF8, 0xFF0284C7}),
            new Preset(
                    PRESET_RED, "Crimson Red", "Deep burgundy surfaces with crimson accents",
                    0xFF130809, 0xFFCF1742,
                    new Palette(
                            0xFF130809, 0xFF211012, 0xFF30171A, 0xFF472227,
                            0xFFFAF2F2, 0xFFC7A3A7, 0xFFCF1742, 0xFFFFFFFF,
                            0xFFFDA4AF, 0xFFCF1742, 0xFF3C1D21, 0xFF8F5E64),
                    new Palette(
                            0xFF260A0F, 0xFF381018, 0xFF4D1621, 0xFF661F2D,
                            0xFFFFF2F3, 0xFFDDAEB4, 0xFFCF1742, 0xFFFFFFFF,
                            0xFFFEB2BC, 0xFFCF1742, 0xFF5C1B28, 0xFFA86D75),
                    new Palette(
                            0xFFFFF9FA, 0xFFFCEEEF, 0xFFF7DFE2, 0xFFEECCD0,
                            0xFF210A0D, 0xFF6E454A, 0xFFBE123C, 0xFFFFFFFF,
                            0xFF9F1239, 0xFFBE123C, 0xFFF3D5D8, 0xFF9C6970),
                    0xFF9F1239, 0xFFBE123C,
                    0xFFF43F5E, 0xFFBE123C,
                    new int[]{0xFFFECDD3, 0xFFFB7185, 0xFFCF1742}),
    };

    private static final ThreadLocal<Boolean> sDirectThreadIsDefault = new ThreadLocal<>();

    private static volatile boolean sInstalled;
    private static volatile boolean sResMapInit;
    private static volatile String sResMapKey;
    private static SparseIntArray sDarkResMap;
    private static SparseIntArray sLightResMap;
    private static volatile int sDirectDarkSemanticId;
    private static volatile int sDirectDarkPrismId;
    private static volatile int sFeurLikeHeartAttrId = -1;
    private static volatile int sFeurStockRedAttrId = -1;
    private static volatile int sNewsTabViewId = -1;
    private static final Map<View, Boolean> sHiddenFollowButtons =
            Collections.synchronizedMap(new WeakHashMap<View, Boolean>());

    private Themes() {}

    /** Look up a preset by id, falling back to Default. */
    public static Preset byId(String id) {
        if (id != null) {
            for (Preset preset : PRESETS) {
                if (preset.id.equals(id)) return preset;
            }
        }
        return PRESETS[0];
    }

    /** Currently selected preset from {@link Config}. */
    public static Preset activePreset() {
        return byId(Config.getThemePreset());
    }

    /** True when any non-Default theme is active. */
    public static boolean isActive() {
        return !PRESET_DEFAULT.equals(activePreset().id);
    }

    /** True when pure #000000 OLED dark surfaces should be used for the active preset. */
    public static boolean isAmoledActive() {
        String id = activePreset().id;
        return PRESET_AMOLED.equals(id) || (!PRESET_DEFAULT.equals(id) && Config.isThemeAmoledBg());
    }

    /** True when vivid tinted dark surfaces should be used for the active preset. */
    public static boolean isVividActive() {
        String id = activePreset().id;
        return !PRESET_DEFAULT.equals(id) && !PRESET_AMOLED.equals(id) && Config.isThemeVividBg();
    }

    /** True when default outgoing DM bubbles should be tinted by the active theme. */
    public static boolean isDmBubblesActive() {
        return isActive() && Config.isThemeDmBubblesEnabled();
    }

    /** True when active navigation/header icons should adopt the theme's accent. */
    public static boolean isActiveIconsActive() {
        return isActive() && Config.isThemeActiveIcons();
    }

    /** True when unseen default Story rings should adopt the theme's gradient. */
    public static boolean isStoryRingsActive() {
        return isActive() && Config.isThemeStoryRings();
    }

    /** True when notification dots & unread count badges should adopt the theme's accent. */
    public static boolean isNotifBadgesActive() {
        return isActive() && Config.isThemeNotifBadges();
    }

    /** True when filled Like hearts should adopt the theme's accent. */
    public static boolean isLikeHeartActive() {
        return isActive() && Config.isThemeLikeHeart();
    }

    /** Whether {@code context} is currently in Android Night mode. */
    public static boolean isNightMode(Context context) {
        if (context == null) return true;
        try {
            Resources res = context.getResources();
            if (res == null) return true;
            return (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** Active palette resolved for {@code dark} mode and surface style modifiers. */
    public static Palette activePalette(boolean dark) {
        Preset preset = activePreset();
        if (!dark) return preset.light;
        if (isAmoledActive() && !PRESET_AMOLED.equals(preset.id)) {
            return preset.dark.withAmoledSurfaces();
        }
        if (isVividActive()) {
            return preset.vividDark;
        }
        return preset.dark;
    }

    /** Relative luminance per WCAG 2.1 in [0, 1]. */
    public static double relativeLuminance(int argb) {
        double r = linearize(Color.red(argb) / 255.0);
        double g = linearize(Color.green(argb) / 255.0);
        double b = linearize(Color.blue(argb) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private static double linearize(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** True when {@code argb} is light enough to require dark system-bar icons. */
    public static boolean isColorLight(int argb) {
        return relativeLuminance(argb) > 0.4;
    }

    // -------------------------------------------------------------------------
    // Pipeline 1: Android Resources.Theme overlays (LX/00UI hooks + option layers)
    // -------------------------------------------------------------------------

    /** Hook for Instagram's day/night style overlay applicator (LX/00UI->A04). */
    public static void applyTheme(Context context) {
        if (context == null || !isActive()) return;
        applyStyleByVariant(context, isNightMode(context));
    }

    /** Hook for Instagram's forced-dark ContextThemeWrapper (LX/00UI->A01). */
    public static void applyDarkTheme(Context context) {
        if (context == null || !isActive()) return;
        applyStyleByVariant(context, true);
    }

    /** Hook for Instagram's forced-light ContextThemeWrapper (LX/00UI->A03). */
    public static void applyLightTheme(Context context) {
        if (context == null || !isActive()) return;
        applyStyleByVariant(context, false);
    }

    private static void applyStyleByVariant(Context context, boolean dark) {
        try {
            Resources res = context.getResources();
            String pkg = context.getPackageName();
            Resources.Theme theme = context.getTheme();
            if (theme == null) return;
            applyThemeOverlays(theme, res, pkg, dark, false);
        } catch (Throwable ignored) {
        }
    }

    private static void applyThemeOverlays(Resources.Theme theme, Resources res, String pkg,
                                           boolean dark, boolean includeDirect) {
        int baseId = resolveOverlayStyle(res, pkg, "FeurTheme_", dark);
        if (baseId != 0) theme.applyStyle(baseId, true);
        if (includeDirect) {
            int directId = resolveOverlayStyle(res, pkg, "FeurDirect_", dark);
            if (directId != 0) theme.applyStyle(directId, true);
        }
        if (isActiveIconsActive()) {
            int iconsId = resolveOverlayStyle(res, pkg, "FeurOpt_icons_", dark);
            if (iconsId != 0) theme.applyStyle(iconsId, true);
        }
        if (isNotifBadgesActive()) {
            int badgesId = resolveOverlayStyle(res, pkg, "FeurOpt_badges_", dark);
            if (badgesId != 0) theme.applyStyle(badgesId, true);
        }
        if (isLikeHeartActive()) {
            int heartId = resolveOverlayStyle(res, pkg, "FeurOpt_heart_", dark);
            if (heartId != 0) theme.applyStyle(heartId, true);
        }
    }

    private static String activeVariantSuffix(String id, boolean dark) {
        if (!dark) return "light";
        if (PRESET_AMOLED.equals(id)) return "dark";
        if (isAmoledActive()) return "amoled";
        if (isVividActive()) return "vivid";
        return "dark";
    }

    private static int resolveOverlayStyle(Resources res, String pkg, String prefix, boolean dark) {
        if (res == null || !isActive()) return 0;
        String id = activePreset().id;
        String name = prefix + id + "_" + activeVariantSuffix(id, dark);
        int resId = res.getIdentifier(name, "style", pkg);
        if (resId == 0 && !"com.instagram.android".equals(pkg)) {
            resId = res.getIdentifier(name, "style", "com.instagram.android");
        }
        return resId;
    }

    /**
     * Hook inserted right after {@code CONST attr/igds_color_icon_badge} inside
     * Like-heart drawing methods so Like hearts and Notification badges stay
     * 100% independent despite Instagram sharing {@code igds_color_icon_badge} for both.
     */
    public static int likeHeartAttr(int origAttrId) {
        if (!isActive()) return origAttrId;
        boolean tintHeart = isLikeHeartActive();
        boolean tintBadges = isNotifBadgesActive();
        if (!tintHeart && !tintBadges) return origAttrId;
        ensureHeartAttrIds();
        if (tintHeart && sFeurLikeHeartAttrId > 0) return sFeurLikeHeartAttrId;
        if (!tintHeart && tintBadges && sFeurStockRedAttrId > 0) return sFeurStockRedAttrId;
        return origAttrId;
    }

    private static void ensureHeartAttrIds() {
        if (sFeurLikeHeartAttrId >= 0) return;
        try {
            Context app = Config.getAppContext();
            if (app == null) return;
            Resources res = app.getResources();
            String pkg = app.getPackageName();
            int heartId = res.getIdentifier("feur_like_heart_color", "attr", pkg);
            if (heartId == 0 && !"com.instagram.android".equals(pkg)) {
                heartId = res.getIdentifier("feur_like_heart_color", "attr", "com.instagram.android");
            }
            int redId = res.getIdentifier("feur_stock_heart_red", "attr", pkg);
            if (redId == 0 && !"com.instagram.android".equals(pkg)) {
                redId = res.getIdentifier("feur_stock_heart_red", "attr", "com.instagram.android");
            }
            sFeurLikeHeartAttrId = heartId;
            sFeurStockRedAttrId = redId;
        } catch (Throwable ignored) {
            sFeurLikeHeartAttrId = 0;
            sFeurStockRedAttrId = 0;
        }
    }

    // -------------------------------------------------------------------------
    // Pipeline 2: Direct Context.getColor / Resources.getColor O(1) remap
    // -------------------------------------------------------------------------

    public static int getColor(Context context, int resId) {
        if (context == null) return 0;
        if (isActive()) {
            try {
                int mapped = lookupRemappedColor(context.getResources(), context.getPackageName(),
                        resId, isNightMode(context));
                if (mapped != 0) return mapped;
            } catch (Throwable ignored) {
            }
        }
        return context.getColor(resId);
    }

    @SuppressWarnings("deprecation")
    public static int getColor(Resources res, int resId) {
        if (res == null) return 0;
        if (isActive()) {
            try {
                boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                        == Configuration.UI_MODE_NIGHT_YES;
                Context app = Config.getAppContext();
                String pkg = app != null ? app.getPackageName() : "com.instagram.android";
                int mapped = lookupRemappedColor(res, pkg, resId, dark);
                if (mapped != 0) return mapped;
            } catch (Throwable ignored) {
            }
        }
        return res.getColor(resId);
    }

    public static int getColor(Resources res, int resId, Resources.Theme theme) {
        if (res == null) return 0;
        if (isActive()) {
            try {
                boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                        == Configuration.UI_MODE_NIGHT_YES;
                Context app = Config.getAppContext();
                String pkg = app != null ? app.getPackageName() : "com.instagram.android";
                int mapped = lookupRemappedColor(res, pkg, resId, dark);
                if (mapped != 0) return mapped;
            } catch (Throwable ignored) {
            }
        }
        return res.getColor(resId, theme);
    }

    private static int lookupRemappedColor(Resources res, String pkg, int resId, boolean dark) {
        if (res == null || resId == 0) return 0;
        ensureResMaps(res, pkg);
        SparseIntArray map = dark ? sDarkResMap : sLightResMap;
        return map == null ? 0 : map.get(resId, 0);
    }

    private static void ensureResMaps(Resources res, String pkg) {
        String key = activePreset().id + ":" + isAmoledActive() + ":" + isVividActive()
                + ":" + isNotifBadgesActive() + ":" + isActiveIconsActive();
        if (sResMapInit && key.equals(sResMapKey)) return;
        synchronized (Themes.class) {
            if (sResMapInit && key.equals(sResMapKey)) return;
            Palette d = activePalette(true);
            Palette l = activePalette(false);

            SparseIntArray darkMap = new SparseIntArray(40);
            SparseIntArray lightMap = new SparseIntArray(28);

            // Dark-mode Prism & IGDS semantic surface/text/accent colour IDs.
            putColor(darkMap, res, pkg, "camera_settings_background", d.bgPrimary);
            putColor(darkMap, res, pkg, "igds_primary_background", d.bgPrimary);
            putColor(darkMap, res, pkg, "igds_prism_gray_1600", d.bgPrimary);
            putColor(darkMap, res, pkg, "meta_ai_fullscreen_primary_background", d.bgPrimary);
            putColor(darkMap, res, pkg, "bds_grey_10", d.bgPrimary);

            putColor(darkMap, res, pkg, "igds_prism_gray_1500", d.bgElevated);
            putColor(darkMap, res, pkg, "igds_elevated_background", d.bgElevated);
            putColor(darkMap, res, pkg, "meta_ai_bottom_sheet_primary_background", d.bgElevated);
            putColor(darkMap, res, pkg, "bds_grey_9", d.bgElevated);

            putColor(darkMap, res, pkg, "camera_settings_secondary_background", d.bgSecondary);
            putColor(darkMap, res, pkg, "igds_secondary_background", d.bgSecondary);
            putColor(darkMap, res, pkg, "igds_prism_gray_1400", d.bgSecondary);
            putColor(darkMap, res, pkg, "igds_prism_gray_10", d.bgSecondary);
            putColor(darkMap, res, pkg, "context_line_color", d.bgSecondary);
            putColor(darkMap, res, pkg, "bds_grey_8", d.bgSecondary);

            putColor(darkMap, res, pkg, "camera_settings_switch_track_off", d.bgContainerHigh);
            putColor(darkMap, res, pkg, "igds_prism_gray_1300", d.bgContainerHigh);
            putColor(darkMap, res, pkg, "igds_prism_gray_1200", d.divider);

            putColor(darkMap, res, pkg, "camera_settings_control_selected", d.textPrimary);
            putColor(darkMap, res, pkg, "igds_primary_text", d.textPrimary);
            if (isActiveIconsActive()) {
                putColor(darkMap, res, pkg, "igds_primary_icon", d.accentText);
            }
            putColor(darkMap, res, pkg, "camera_settings_control_unselected", d.textSecondary);
            putColor(darkMap, res, pkg, "igds_secondary_text", d.textSecondary);

            putColor(darkMap, res, pkg, "gallerykit_selection_circle_selected", d.accentSafeWhite);
            putColor(darkMap, res, pkg, "igds_primary_button", d.accentSafeWhite);
            putColor(darkMap, res, pkg, "igds_prism_indigo_0800", d.accentSafeWhite);
            putColor(darkMap, res, pkg, "igds_prism_indigo_0900", d.accentSafeWhite);
            if (isNotifBadgesActive()) {
                putColor(darkMap, res, pkg, "badge_color", d.accentSafeWhite);
                putColor(darkMap, res, pkg, "igds_icon_badge", d.accentSafeWhite);
            }

            putColor(darkMap, res, pkg, "igds_prism_indigo_02", d.accentText);
            putColor(darkMap, res, pkg, "igds_prism_indigo_0500", d.accentText);
            putColor(darkMap, res, pkg, "igds_prism_indigo_0600", d.accentText);
            putColor(darkMap, res, pkg, "igds_prism_indigo_0700", d.accentText);
            putColor(darkMap, res, pkg, "igds_prism_bright_text_link_dark", d.accentText);
            putColor(darkMap, res, pkg, "igds_link", d.accentText);

            // Light-mode semantic surface/text/accent colour IDs.
            putColor(lightMap, res, pkg, "igds_primary_background", l.bgPrimary);
            putColor(lightMap, res, pkg, "igds_elevated_background", l.bgElevated);
            putColor(lightMap, res, pkg, "fds_gray_95_deprecated", l.bgSecondary);
            putColor(lightMap, res, pkg, "igds_secondary_background", l.bgSecondary);
            putColor(lightMap, res, pkg, "igds_primary_text", l.textPrimary);
            if (isActiveIconsActive()) {
                putColor(lightMap, res, pkg, "igds_primary_icon", l.accentText);
            }
            putColor(lightMap, res, pkg, "igds_secondary_text", l.textSecondary);
            putColor(lightMap, res, pkg, "gallerykit_selection_circle_selected", l.accentSafeWhite);
            putColor(lightMap, res, pkg, "igds_primary_button", l.accentSafeWhite);
            putColor(lightMap, res, pkg, "igds_prism_indigo_0800", l.accentSafeWhite);
            putColor(lightMap, res, pkg, "igds_prism_indigo_0900", l.accentSafeWhite);
            if (isNotifBadgesActive()) {
                putColor(lightMap, res, pkg, "badge_color", l.accentSafeWhite);
                putColor(lightMap, res, pkg, "igds_icon_badge", l.accentSafeWhite);
            }
            putColor(lightMap, res, pkg, "igds_prism_indigo_1200", l.accentText);
            putColor(lightMap, res, pkg, "igds_prism_bright_text_link_light", l.accentText);
            putColor(lightMap, res, pkg, "igds_link", l.accentText);

            sDarkResMap = darkMap;
            sLightResMap = lightMap;
            sResMapKey = key;
            sResMapInit = true;
        }
    }

    private static void putColor(SparseIntArray map, Resources res, String pkg, String name, int argb) {
        int id = res.getIdentifier(name, "color", pkg);
        if (id == 0 && !"com.instagram.android".equals(pkg)) {
            id = res.getIdentifier(name, "color", "com.instagram.android");
        }
        if (id != 0) map.put(id, argb);
    }

    // -------------------------------------------------------------------------
    // Pipeline 3: Jetpack Compose BasePrismColors / BasePrismColorsV2
    // -------------------------------------------------------------------------

    public static void applyComposeColors() {
        if (!isActive()) return;
        Palette d = activePalette(true);
        Palette l = activePalette(false);

        try {
            Class<?> v2 = Class.forName("com.instagram.compose.core.theme.BasePrismColorsV2");
            setComposeColor(v2, "GRAY_1600", d.bgPrimary);
            setComposeColor(v2, "GRAY_1500", d.bgElevated);
            setComposeColor(v2, "GRAY_1400", d.bgSecondary);
            setComposeColor(v2, "GRAY_1400_95_TRANSPARENT", withAlpha(d.bgSecondary, 0xF2));
            setComposeColor(v2, "GRAY_1300", d.bgContainerHigh);
            setComposeColor(v2, "GRAY_1300_80_TRANSPARENT", withAlpha(d.bgContainerHigh, 0xCC));
            setComposeColor(v2, "GRAY_1200", d.divider);
            setComposeColor(v2, "GRAY_1100", d.divider);
            setComposeColor(v2, "GRAY_1000", d.outline);
            setComposeColor(v2, "GRAY_0700", d.textSecondary);
            setComposeColor(v2, "GRAY_0100", l.bgElevated);
            setComposeColor(v2, "GRAY_0100_80_TRANSPARENT", withAlpha(l.bgElevated, 0xCC));
            setComposeColor(v2, "GRAY_0200", l.bgSecondary);
            setComposeColor(v2, "GRAY_0300", l.bgContainerHigh);

            setComposeColor(v2, "INDIGO_0500", d.accentText);
            setComposeColor(v2, "INDIGO_0600", d.accentText);
            setComposeColor(v2, "INDIGO_0700", d.accentText);
            setComposeColor(v2, "INDIGO_0800", d.accentSafeWhite);
            setComposeColor(v2, "INDIGO_0900", d.accentSafeWhite);
            setComposeColor(v2, "INDIGO_1000", d.accentSafeWhite);
            setComposeColor(v2, "INDIGO_1100", l.accentText);
            setComposeColor(v2, "INDIGO_1200", l.accentText);
            setComposeColor(v2, "INDIGO_1300", l.accentText);
            setComposeColor(v2, "INDIGO_1400", l.accentText);
        } catch (Throwable ignored) {
        }

        try {
            Class<?> v1 = Class.forName("com.instagram.compose.core.theme.BasePrismColors");
            setComposeColor(v1, "GRAY_10", d.bgPrimary);
            setComposeColor(v1, "GRAY_10_ALPHA_80", withAlpha(d.bgPrimary, 0xCC));
            setComposeColor(v1, "GRAY_10_ALPHA_70", withAlpha(d.bgPrimary, 0xB3));
            setComposeColor(v1, "GRAY_9", d.bgElevated);
            setComposeColor(v1, "GRAY_9_ALPHA_95", withAlpha(d.bgElevated, 0xF2));
            setComposeColor(v1, "GRAY_8", d.bgSecondary);
            setComposeColor(v1, "GRAY_8_ALPHA_80", withAlpha(d.bgSecondary, 0xCC));
            setComposeColor(v1, "GRAY_7", d.bgContainerHigh);
            setComposeColor(v1, "GRAY_1", l.bgElevated);
            setComposeColor(v1, "GRAY_2", l.bgSecondary);

            setComposeColor(v1, "INDIGO_4", d.accentText);
            setComposeColor(v1, "INDIGO_400", d.accentText);
            setComposeColor(v1, "INDIGO_5", d.accentSafeWhite);
            setComposeColor(v1, "INDIGO_6", l.accentText);
            setComposeColor(v1, "INDIGO_7", l.accentText);
        } catch (Throwable ignored) {
        }
    }

    private static void setComposeColor(Class<?> cls, String fieldName, int argb) {
        try {
            Field f = cls.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.setLong(null, (((long) argb) & 0xFFFFFFFFL) << 32);
        } catch (Throwable ignored) {
        }
    }

    private static int withAlpha(int argb, int alpha) {
        return (argb & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    // -------------------------------------------------------------------------
    // Story rings (GradientSpinner + RingSpecImpl, keeping Close Friends green)
    // -------------------------------------------------------------------------

    /** Hook in {@code RingSpecImpl.<init>}: tints default story rings only. */
    public static List<String> overrideStoryRingSpecColors(String name, List<String> colors) {
        if (!isStoryRingsActive() || colors == null || colors.size() < 2) return colors;
        Object first = colors.get(0);
        if (!(first instanceof String)) return colors;
        if (name != null) {
            String lower = name.toLowerCase(Locale.US);
            if (lower.contains("close_friends") || lower.contains("exclusive")
                    || lower.contains("live") || lower.contains("fan_club")
                    || lower.contains("pride") || lower.contains("hall_pass")) {
                return colors;
            }
            if (!"default".equals(lower) && !"default_brand_update".equals(lower)
                    && !isDefaultRingHexList(colors)) {
                return colors;
            }
        } else if (!isDefaultRingHexList(colors)) {
            return colors;
        }
        int[] gradient = interpolateRing(activePreset().storyRing, colors.size());
        List<String> out = new ArrayList<>(gradient.length);
        for (int c : gradient) {
            out.add(String.format(Locale.US, "#%06X", c & 0x00FFFFFF));
        }
        return out;
    }

    /** Hook before {@code GradientSpinner.A0Q = colors}: tints default unseen rings only. */
    public static int[] overrideStoryRingColors(int[] colors) {
        if (!isStoryRingsActive() || colors == null || colors.length < 2) return colors;
        if (!isDefaultRingIntArray(colors)) return colors;
        return interpolateRing(activePreset().storyRing, colors.length);
    }

    /** Hook after {@code LX/04KN.A01(..., int[] out, ...)} fills a spinner array in-place. */
    public static void overrideStoryRingColorsInPlace(int[] colors) {
        if (!isStoryRingsActive() || colors == null || colors.length < 2) return;
        if (!isDefaultRingIntArray(colors)) return;
        int[] replaced = interpolateRing(activePreset().storyRing, colors.length);
        System.arraycopy(replaced, 0, colors, 0, Math.min(colors.length, replaced.length));
    }

    private static boolean isDefaultRingHexList(List<String> hexes) {
        int[] parsed = new int[hexes.size()];
        for (int i = 0; i < hexes.size(); i++) {
            String s = hexes.get(i);
            if (s == null || s.isEmpty()) return false;
            try {
                parsed[i] = Color.parseColor(s.startsWith("#") ? s : "#" + s);
            } catch (Throwable t) {
                return false;
            }
        }
        return isDefaultRingIntArray(parsed);
    }

    /**
     * Recognises Instagram's warm yellow/orange/pink/magenta/purple unseen story
     * ring while rejecting Close Friends green, grey/seen, and uninitialised arrays.
     */
    private static boolean isDefaultRingIntArray(int[] colors) {
        boolean hasWarmRedPink = false;
        boolean hasYellowOrPurple = false;
        int greenDominant = 0;
        for (int c : colors) {
            if ((c & 0xFF000000) == 0) return false;
            int r = Color.red(c);
            int g = Color.green(c);
            int b = Color.blue(c);
            if (g > r + 25 && g > b + 20) greenDominant++;
            if (r >= 190 && g <= 140) hasWarmRedPink = true; // magenta / rose / red-orange
            if ((r >= 220 && g >= 165 && b <= 110) || (r >= 120 && b >= 150 && g <= 90)) {
                hasYellowOrPurple = true;
            }
        }
        return greenDominant == 0 && hasWarmRedPink && hasYellowOrPurple;
    }

    private static int[] interpolateRing(int[] stops, int count) {
        int[] out = new int[count];
        if (count == 1) {
            out[0] = stops[0];
            return out;
        }
        int segs = stops.length - 1;
        for (int i = 0; i < count; i++) {
            float t = (float) i / (float) (count - 1);
            float scaled = t * segs;
            int idx = Math.min(segs - 1, (int) scaled);
            float frac = scaled - idx;
            int c0 = stops[idx];
            int c1 = stops[idx + 1];
            int r = (int) (Color.red(c0) + (Color.red(c1) - Color.red(c0)) * frac);
            int g = (int) (Color.green(c0) + (Color.green(c1) - Color.green(c0)) * frac);
            int b = (int) (Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * frac);
            out[i] = Color.rgb(r, g, b);
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Active bottom navigation bar tab icon tinting
    // -------------------------------------------------------------------------

    /**
     * Keeps the bottom navigation bar synced with the theme's optional overlays:
     * tints the selected tab icon (leaving the profile avatar untouched) when
     * "Tint active icons" is enabled, and recolours tab &amp; notification dots /
     * unread count badges when "Tint notification badges" is enabled.
     */
    static void installActiveTabTinter(final ViewGroup tabBar) {
        if (tabBar == null || (!isActiveIconsActive() && !isNotifBadgesActive())) return;
        final Runnable sync = () -> syncTabBar(tabBar);
        tabBar.getViewTreeObserver().addOnPreDrawListener(() -> {
            sync.run();
            return true;
        });
        sync.run();
    }

    private static void syncTabBar(ViewGroup tabBar) {
        try {
            Palette p = activePalette(isNightMode(tabBar.getContext()));
            boolean tintIcons = isActiveIconsActive();
            boolean tintBadges = isNotifBadgesActive();
            int count = tabBar.getChildCount();
            for (int i = 0; i < count; i++) {
                View tab = tabBar.getChildAt(i);
                if (tab == null) continue;
                if (tintBadges) {
                    tintBadgeDescendants(tab, p.accentSafeWhite);
                }
                if (!tintIcons) continue;
                // Skip the Profile tab — it displays the user's photo avatar.
                String entry = resourceEntryName(tab);
                if ("profile_tab".equals(entry)) continue;
                boolean selected = tab.isSelected();
                ImageView icon = findTabIcon(tab);
                if (icon == null) continue;
                if (selected) {
                    icon.setColorFilter(p.accentText, PorterDuff.Mode.SRC_IN);
                } else {
                    icon.clearColorFilter();
                }
            }
            if (tintBadges) {
                View root = tabBar.getRootView();
                if (root != null) {
                    int newsId = resolveNewsTabViewId(tabBar.getContext());
                    if (newsId != 0) {
                        View newsTab = root.findViewById(newsId);
                        if (newsTab != null) tintBadgeDescendants(newsTab, p.accentSafeWhite);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int resolveNewsTabViewId(Context context) {
        if (sNewsTabViewId >= 0) return sNewsTabViewId;
        try {
            Resources res = context.getResources();
            String pkg = context.getPackageName();
            int id = res.getIdentifier("news_tab", "id", pkg);
            if (id == 0 && !"com.instagram.android".equals(pkg)) {
                id = res.getIdentifier("news_tab", "id", "com.instagram.android");
            }
            sNewsTabViewId = id;
        } catch (Throwable ignored) {
            sNewsTabViewId = 0;
        }
        return sNewsTabViewId;
    }

    private static String resourceEntryName(View v) {
        if (v == null) return null;
        int id = v.getId();
        if (id == View.NO_ID || (id & 0xFF000000) == 0) return null;
        try {
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void tintBadgeDescendants(View view, int badgeColor) {
        if (view == null) return;
        String entry = resourceEntryName(view);
        if ("notification".equals(entry) || "led_badge".equals(entry)
                || "notification_dot".equals(entry) || "profile_tab_led_notification".equals(entry)
                || "badge".equals(entry)) {
            Drawable bg = view.getBackground();
            if (bg instanceof GradientDrawable) {
                ((GradientDrawable) bg.mutate()).setColor(badgeColor);
            } else if (bg != null) {
                bg.mutate().setColorFilter(badgeColor, PorterDuff.Mode.SRC_IN);
            }
            if (view instanceof ImageView && ((ImageView) view).getDrawable() != null) {
                ((ImageView) view).setColorFilter(badgeColor, PorterDuff.Mode.SRC_IN);
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                tintBadgeDescendants(vg.getChildAt(i), badgeColor);
            }
        }
    }

    private static ImageView findTabIcon(View root) {
        if (root instanceof ImageView) {
            if ("tab_avatar".equals(resourceEntryName(root))) return null;
            return (ImageView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                ImageView found = findTabIcon(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // FollowButton unresolved status guard
    // -------------------------------------------------------------------------

    /**
     * True when Instagram's {@code FollowStatus} enum is unresolved
     * ({@code FollowStatusUnknown} or {@code UNSET_OR_UNRECOGNIZED_ENUM_VALUE}).
     */
    public static boolean isUnknownFollowStatus(Object status) {
        if (status == null) return true;
        if (status instanceof Enum<?>) {
            String name = ((Enum<?>) status).name();
            return "FOLLOWSTATUSUNKNOWN".equals(name)
                    || "UNSET_OR_UNRECOGNIZED_ENUM_VALUE".equals(name)
                    || "UNKNOWN".equals(name);
        }
        String s = status.toString();
        return "FollowStatusUnknown".equals(s) || "UNSET_OR_UNRECOGNIZED_ENUM_VALUE".equals(s);
    }

    /**
     * Prevents Instagram's {@code FollowButtonBase} from rendering an empty,
     * unclickable solid pill (and keeping recycled accessibility labels from
     * another row) when a user's {@code FollowStatus} stays unresolved. Uses
     * {@link View#INVISIBLE} to keep row alignment intact and restores
     * {@link View#VISIBLE} as soon as the button is bound to a resolved status.
     */
    public static void syncFollowButtonState(TextView button, Object status) {
        if (button == null) return;
        try {
            CharSequence text = button.getText();
            boolean emptyText = text == null || text.length() == 0;
            if (isUnknownFollowStatus(status) && emptyText) {
                button.setContentDescription(null);
                sHiddenFollowButtons.put(button, Boolean.TRUE);
                if (button.getVisibility() == View.VISIBLE) {
                    button.setVisibility(View.INVISIBLE);
                }
            } else if (sHiddenFollowButtons.remove(button) != null
                    && button.getVisibility() == View.INVISIBLE) {
                button.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // Pipeline 4: Direct Messages + System Bars + FeurStagram Settings palette
    // -------------------------------------------------------------------------

    private static volatile Field sDirectThemeIdField;
    private static volatile boolean sDirectThemeIdFieldResolved;

    /**
     * Stub rewritten by {@code ThemePatch} to the obfuscated {@code DirectThreadThemeInfo}
     * theme-ID String field name (e.g. {@code "A0z"} on 459).
     */
    public static String directThemeIdFieldName() {
        return "A0z";
    }

    public static boolean isDefaultDirectTheme(Object directThreadThemeInfo) {
        if (directThreadThemeInfo == null) return true;
        try {
            String id = readDirectThemeId(directThreadThemeInfo);
            return id == null || id.isEmpty() || "0".equals(id)
                    || "3259963564026002".equals(id)
                    || "1652456634878319".equals(id);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String readDirectThemeId(Object themeInfo) {
        try {
            if (!sDirectThemeIdFieldResolved) {
                sDirectThemeIdFieldResolved = true;
                String name = directThemeIdFieldName();
                if (name != null && !name.isEmpty()) {
                    try {
                        Field f = themeInfo.getClass().getDeclaredField(name);
                        f.setAccessible(true);
                        sDirectThemeIdField = f;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (sDirectThemeIdField != null) {
                Object val = sDirectThemeIdField.get(themeInfo);
                if (val instanceof String) return (String) val;
            }
            for (Field f : themeInfo.getClass().getDeclaredFields()) {
                if (f.getType() != String.class) continue;
                f.setAccessible(true);
                Object val = f.get(themeInfo);
                if ("3259963564026002".equals(val) || "1652456634878319".equals(val)) {
                    sDirectThemeIdField = f;
                    return (String) val;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void enterDirectTheme(Object directThreadThemeInfo) {
        sDirectThreadIsDefault.set(isDefaultDirectTheme(directThreadThemeInfo));
    }

    public static void applyDirectStyle(Resources.Theme theme, int styleId, boolean force) {
        if (theme != null) {
            theme.applyStyle(styleId, force);
        }
        Boolean isDefault = sDirectThreadIsDefault.get();
        sDirectThreadIsDefault.remove();
        if (theme == null || !Boolean.TRUE.equals(isDefault) || !isActive()) return;
        try {
            Context app = Config.getAppContext();
            if (app == null) return;
            Resources res = app.getResources();
            String pkg = app.getPackageName();
            boolean dark = isDirectDarkStyle(res, pkg, styleId, isNightMode(app));
            applyThemeOverlays(theme, res, pkg, dark, true);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isDirectDarkStyle(Resources res, String pkg, int styleId, boolean fallback) {
        if (sDirectDarkSemanticId == 0 && res != null) {
            sDirectDarkSemanticId = res.getIdentifier("IgdsSemanticColorsDark", "style", pkg);
            sDirectDarkPrismId = res.getIdentifier("IgdsPrismSemanticColorsExperimentDark", "style", pkg);
        }
        if (styleId != 0 && (styleId == sDirectDarkSemanticId || styleId == sDirectDarkPrismId)) {
            return true;
        }
        return fallback;
    }

    public static int[] defaultDmBubbleGradient(Context context, Object directThreadThemeInfo, boolean isDark) {
        return defaultDmBubbleGradient(directThreadThemeInfo, isDark);
    }

    public static int[] defaultDmBubbleGradient(Object directThreadThemeInfo, boolean isDark) {
        if (!isDmBubblesActive() || !isDefaultDirectTheme(directThreadThemeInfo)) return null;
        Preset preset = activePreset();
        return new int[]{preset.dmBubbleStart, preset.dmBubbleEnd};
    }

    public static int overrideDirectThemeColor(Object directThreadThemeInfo, boolean isDark, int originalColor) {
        if (originalColor == 0 || !isActive() || !isDefaultDirectTheme(directThreadThemeInfo)) {
            return originalColor;
        }
        return activePalette(isDark).accentSafeWhite;
    }

    static void install(Context context) {
        syncSettingsPalette(context);
        if (sInstalled || !isActive()) return;
        sInstalled = true;
        try {
            Activity activity = Activities.unwrap(context);
            if (activity != null) {
                syncActivityBars(activity);
                Application app = activity.getApplication();
                if (app != null) {
                    app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                        @Override public void onActivityCreated(Activity a, Bundle b) { syncActivityBars(a); }
                        @Override public void onActivityStarted(Activity a) { syncActivityBars(a); }
                        @Override public void onActivityResumed(Activity a) { syncActivityBars(a); }
                        @Override public void onActivityPaused(Activity a) {}
                        @Override public void onActivityStopped(Activity a) {}
                        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                        @Override public void onActivityDestroyed(Activity a) {}
                    });
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static void syncActivityBars(Activity activity) {
        if (activity == null || !isActive()) return;
        try {
            String cls = activity.getClass().getName();
            if (cls.contains("Transparent") || cls.contains("Camera") || cls.contains("Story")) return;
            Window window = activity.getWindow();
            if (window == null) return;
            boolean dark = isNightMode(activity);
            Palette p = activePalette(dark);
            window.setBackgroundDrawable(new ColorDrawable(p.bgPrimary));
            window.setStatusBarColor(p.bgPrimary);
            window.setNavigationBarColor(p.bgPrimary);
            applySystemBarIconContrast(window, p.bgPrimary);
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    static void applySystemBarIconContrast(Window window, int backgroundArgb) {
        if (window == null) return;
        boolean lightBg = isColorLight(backgroundArgb);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBg ? mask : 0, mask);
            }
        } else {
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            int mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mask |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(lightBg ? (flags | mask) : (flags & ~mask));
        }
    }

    /** Push the active theme's tokens into {@link Settings}'s shared palette fields. */
    public static void syncSettingsPalette(Context context) {
        boolean dark = isNightMode(context);
        Palette p = isActive() ? activePalette(dark) : PRESETS[0].dark;
        boolean lightSurface = isColorLight(p.bgPrimary);

        Settings.SURFACE = p.bgPrimary;
        Settings.SURFACE_CONTAINER = p.bgElevated;
        Settings.SURFACE_CONTAINER_HIGH = p.bgSecondary;
        Settings.ON_SURFACE = p.textPrimary;
        Settings.ON_SURFACE_VARIANT = p.textSecondary;
        Settings.OUTLINE = p.outline;
        Settings.OUTLINE_VARIANT = p.bgContainerHigh;
        Settings.PRIMARY = p.accentFill;
        Settings.ON_PRIMARY = p.onAccent;
        Settings.ERROR = p.accentFill;
        Settings.ON_ERROR = p.onAccent;
        Settings.DIVIDER = p.divider;
        Settings.RIPPLE = lightSurface ? 0x1F000000 : 0x26FFFFFF;
    }
}
