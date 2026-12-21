package com.feurstagram.extension;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Ghost mode "Keep view-once media":
 * <ul>
 *   <li>Converts unexpired {@code once} and {@code replayable} DM media into
 *       {@code permanent} during JSON parsing so they stay viewable and saveable
 *       directly in the conversation.</li>
 *   <li>Suppresses the {@code direct_v2/visual_threads/%s/item_seen/} receipt
 *       and tracks locally viewed items so the sender never gets "Opened".</li>
 *   <li>Shows a discreet caption under converted bubbles indicating how the
 *       media was originally sent and when its CDN link expires.</li>
 * </ul>
 */
public final class EphemeralMedia {

    static final String MODE_PERMANENT = "permanent";
    static final String MODE_ONCE = "once";
    static final String MODE_REPLAYABLE = "replayable";
    static final String MODE_KEEP_IN_CHAT = "keep_in_chat";

    private static final String MODES_PREFS = "feurstagram_ephemeral_modes";
    private static final String SEEN_PREFS = "feurstagram_ephemeral_seen";
    private static final String IMAGE_URL_CLASS = "com.instagram.model.mediasize.ExtendedImageUrl";
    private static final long MICROS = 1_000_000L;
    private static final long PRUNE_AFTER_SECS = 48L * 3600L;

    private static final Set<Object> SERVER_PARSERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static int sBubbleId = -1;
    private static int sPlaceholderId = -1;
    private static long sLastPruneMillis;

    private EphemeralMedia() {}

    // --- Bridge stubs rewritten at patch time by EphemeralMediaPatch -----------

    static String directItemId(Object directItem) { return null; }
    static String sessionUserId(Object userSession) { return null; }

    // --- Pure conversion logic (unit-testable on desktop JVM) ------------------

    /**
     * Decide what original mode to persist for {@code expireAtSecs} so a later
     * read from Instagram's local cache (already converted to {@code permanent})
     * never overwrites {@code once} or {@code replayable}.
     */
    static String resolveRecordedMode(String rawViewMode, boolean fromServer, String existingSaved) {
        if (rawViewMode == null || rawViewMode.isEmpty()) return existingSaved;
        String mode = (MODE_PERMANENT.equals(rawViewMode) && fromServer)
                ? MODE_KEEP_IN_CHAT : rawViewMode;
        if (existingSaved == null || existingSaved.isEmpty()
                || (MODE_PERMANENT.equals(existingSaved) && !MODE_PERMANENT.equals(mode))) {
            return mode;
        }
        return existingSaved;
    }

    /**
     * Compute the effective {@code view_mode} to hand back to Instagram's parser.
     */
    static String computeViewMode(Long expireAtSecs, String viewMode, boolean keepEphemeral, long nowMillis) {
        if (!keepEphemeral || expireAtSecs == null || viewMode == null) return viewMode;
        long expireAtMillis = expireAtSecs * 1000L;
        if (nowMillis <= expireAtMillis && !MODE_PERMANENT.equals(viewMode)) {
            return MODE_PERMANENT;
        }
        return viewMode;
    }

    static boolean isPrunableEntry(String key, long nowSecs) {
        try {
            long expireSecs = Long.parseLong(key);
            return expireSecs > 0 && nowSecs - expireSecs > PRUNE_AFTER_SECS;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // --- Runtime hooks called from EphemeralMediaPatch -------------------------

    /** Mark a parser wrapping raw HTTP response bytes (distinct from local cache parsers). */
    public static void markServerParser(Object parser) {
        if (parser != null) SERVER_PARSERS.add(parser);
    }

    /** Called by the ephemeral-media JSON parser with the parsed expiry, mode and parser. */
    public static String transformViewMode(Long expireAtSecs, String viewMode, Object parser) {
        long nowMillis = System.currentTimeMillis();
        recordOriginalMode(expireAtSecs, viewMode, parser, nowMillis);
        return computeViewMode(expireAtSecs, viewMode, Ghost.keepEphemeral(), nowMillis);
    }

    private static void recordOriginalMode(Long expireAtSecs, String viewMode, Object parser, long nowMillis) {
        if (expireAtSecs == null || viewMode == null) return;
        if (expireAtSecs * 1000L < nowMillis) return;
        try {
            SharedPreferences prefs = prefs(MODES_PREFS);
            if (prefs == null) return;
            String key = String.valueOf(expireAtSecs);
            String existing = prefs.getString(key, "");
            boolean fromServer = parser != null && SERVER_PARSERS.contains(parser);
            String next = resolveRecordedMode(viewMode, fromServer, existing);
            SharedPreferences.Editor edit = null;
            if (next != null && !next.equals(existing)) {
                edit = prefs.edit().putString(key, next);
            }
            if (nowMillis - sLastPruneMillis > 3_600_000L) {
                sLastPruneMillis = nowMillis;
                long nowSecs = nowMillis / 1000L;
                for (String k : prefs.getAll().keySet()) {
                    if (isPrunableEntry(k, nowSecs)) {
                        if (edit == null) edit = prefs.edit();
                        edit.remove(k);
                    }
                }
            }
            if (edit != null) edit.apply();
        } catch (Throwable ignored) {
        }
    }

    /** Suppress the "opened" receipt when Keep view-once media is active, recording locally instead. */
    public static boolean shouldSuppressReceipt(Object userSession, Object directItem) {
        if (!Ghost.keepEphemeral()) return false;
        try {
            String key = seenKey(sessionUserId(userSession), directItem);
            SharedPreferences prefs = prefs(SEEN_PREFS);
            if (key != null && prefs != null) prefs.edit().putBoolean(key, true).apply();
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** Report locally viewed ephemeral items as already read so the unread badge clears on this phone. */
    public static boolean wasLocallyViewed(Object directItem, Object user) {
        if (!Ghost.keepEphemeral()) return false;
        try {
            String key = seenKey(MediaExtractor.userIdOf(user), directItem);
            SharedPreferences prefs = prefs(SEEN_PREFS);
            return key != null && prefs != null && prefs.getBoolean(key, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String seenKey(String viewerId, Object directItem) {
        if (viewerId == null || viewerId.isEmpty() || directItem == null) return null;
        String itemId = directItemId(directItem);
        return itemId == null || itemId.isEmpty() ? null : viewerId + ":" + itemId;
    }

    /**
     * Called when an {@code IgRecyclerViewAdapter} binds a row. When the row is
     * a DM photo/video bubble converted from view-once/replayable, renders a
     * discreet label underneath it (and hides any stale label on recycled rows).
     */
    public static void onRowBound(View rowView, Object model) {
        try {
            if (rowView == null || model == null) return;
            Context context = rowView.getContext();
            if (sBubbleId == -1) {
                sBubbleId = Hiders.resolveId(context, "message_content_visual_thumbnail_bubble_container");
                sPlaceholderId = Hiders.resolveId(context, "message_placeholder_container");
            }
            if (sBubbleId == 0) return;
            View bubble = rowView.findViewById(sBubbleId);
            if (bubble == null) return;

            ViewGroup placeholder = placeholderOf(bubble);
            if (placeholder == null) return;

            EphemeralCaptionView existing = findCaption(placeholder);
            if (!Ghost.keepEphemeral()) {
                if (existing != null) existing.setVisibility(View.GONE);
                return;
            }

            Long expireAtSecs = findRecordedExpiry(model);
            String label = expireAtSecs == null ? null : formatLabel(context, expireAtSecs);
            if (label == null) {
                if (existing != null) existing.setVisibility(View.GONE);
                return;
            }
            EphemeralCaptionView caption = existing != null ? existing : addCaption(placeholder, bubble);
            caption.setText(label);
            caption.setVisibility(View.VISIBLE);
        } catch (Throwable ignored) {
        }
    }

    private static String formatLabel(Context context, long expireAtSecs) {
        SharedPreferences prefs = prefs(MODES_PREFS);
        if (prefs == null) return null;
        String mode = prefs.getString(String.valueOf(expireAtSecs), "");
        String how;
        if (MODE_ONCE.equals(mode)) {
            how = "View once";
        } else if (MODE_REPLAYABLE.equals(mode)) {
            how = "Replayable";
        } else {
            return null;
        }
        long expireMillis = expireAtSecs * 1000L;
        if (expireMillis < System.currentTimeMillis()) {
            return how + " · expired";
        }
        String until = DateUtils.formatDateTime(context, expireMillis,
                DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_ABBREV_MONTH);
        return how + " · until " + until;
    }

    private static ViewGroup placeholderOf(View bubble) {
        View parent = bubble.getParent() instanceof View ? (View) bubble.getParent() : null;
        View grandParent = parent != null && parent.getParent() instanceof View ? (View) parent.getParent() : null;
        if (grandParent instanceof ViewGroup
                && (sPlaceholderId == 0 || grandParent.getId() == sPlaceholderId)) {
            return (ViewGroup) grandParent;
        }
        return null;
    }

    private static EphemeralCaptionView findCaption(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof EphemeralCaptionView) return (EphemeralCaptionView) child;
        }
        return null;
    }

    private static EphemeralCaptionView addCaption(ViewGroup placeholder, View bubble) {
        Context context = placeholder.getContext();
        EphemeralCaptionView caption = new EphemeralCaptionView(context);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        caption.setTextColor(night == Configuration.UI_MODE_NIGHT_NO ? 0xFF737373 : 0xFFA8A8A8);
        int padV = Settings.dp(context, 4);
        caption.setPadding(0, padV, 0, padV);
        ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        View row = (View) bubble.getParent();
        row.post(() -> {
            ViewGroup.LayoutParams lp = caption.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) lp).setMarginStart(row.getLeft() + bubble.getLeft());
                caption.setLayoutParams(lp);
            }
        });
        placeholder.addView(caption, placeholder.indexOfChild(row) + 1, params);
        return caption;
    }

    private static Long findRecordedExpiry(Object model) {
        SharedPreferences prefs = prefs(MODES_PREFS);
        if (prefs == null) return null;
        Map<Object, Boolean> visited = new IdentityHashMap<>();
        ArrayDeque<Object> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        visited.put(model, Boolean.TRUE);
        queue.add(model);
        depths.add(0);
        while (!queue.isEmpty() && visited.size() < 800) {
            Object current = queue.poll();
            int depth = depths.poll();
            if (depth >= 4) continue;
            if (current instanceof Iterable<?>) {
                int seen = 0;
                for (Object elem : (Iterable<?>) current) {
                    if (++seen > 4) break;
                    if (elem == null || visited.containsKey(elem)) continue;
                    if (IMAGE_URL_CLASS.equals(elem.getClass().getName())) {
                        Long found = expiryInImageUrl(elem, prefs);
                        if (found != null) return found;
                    }
                    if (!isFramework(elem.getClass())) {
                        visited.put(elem, Boolean.TRUE);
                        queue.add(elem);
                        depths.add(depth + 1);
                    }
                }
                continue;
            }
            for (Class<?> c = current.getClass(); c != null && !isFramework(c); c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                    try {
                        field.setAccessible(true);
                        Object value = field.get(current);
                        if (value == null || visited.containsKey(value)) continue;
                        if (IMAGE_URL_CLASS.equals(value.getClass().getName())) {
                            Long found = expiryInImageUrl(value, prefs);
                            if (found != null) return found;
                        }
                        if (value instanceof Iterable<?>) {
                            visited.put(value, Boolean.TRUE);
                            queue.add(value);
                            depths.add(depth + 1);
                            continue;
                        }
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

    private static Long expiryInImageUrl(Object imageUrl, SharedPreferences prefs) {
        for (Field field : imageUrl.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(imageUrl);
                if (value instanceof Long) {
                    long micros = (Long) value;
                    if (micros > 0 && micros % MICROS == 0) {
                        long secs = micros / MICROS;
                        if (prefs.contains(String.valueOf(secs))) return secs;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static SharedPreferences prefs(String name) {
        Context app = Config.getAppContext();
        return app == null ? null : app.getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    private static boolean isFramework(Class<?> cls) {
        String name = cls.getName();
        return name.startsWith("java.") || name.startsWith("android.")
                || name.startsWith("androidx.") || name.startsWith("kotlin.");
    }

    /** Recognised by class rather than View.setTag. */
    private static final class EphemeralCaptionView extends TextView {
        EphemeralCaptionView(Context context) {
            super(context);
        }
    }
}
