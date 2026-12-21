package com.feurstagram.extension;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * UI entry points for media downloads across Stories, Posts/Carousels, Reels,
 * DMs (photos, videos, collages, voice notes) and the full-screen view-once
 * viewer. Built entirely in code with FeurStagram's monochrome Material 3 palette.
 */
public final class MediaDownloadUi {

    private static final String TAG = "FeurStagram";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<Class<?>, Field> STORY_CONTAINER_FIELDS = new WeakHashMap<>();
    private static final ThreadLocal<PendingReelMenu> PENDING_REEL_MENU = new ThreadLocal<>();
    private static volatile Object sDownloadMenuOption;
    private static volatile boolean sOverflowIconFixed;

    private static final class PendingReelMenu {
        final Context context;
        final Object mediaOrItem;
        final int carouselIndex;
        PendingReelMenu(Context context, Object mediaOrItem, int carouselIndex) {
            this.context = context;
            this.mediaOrItem = mediaOrItem;
            this.carouselIndex = carouselIndex;
        }
    }

    private MediaDownloadUi() {}

    /** Fast toggle check called from bytecode hooks. */
    public static boolean isEnabled() {
        try {
            return Config.isDownloadEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    // --- Bridge stubs rewritten at patch time by MediaDownloadPatch ------------

    static Object storyItemMedia(Object reelItem) { return null; }
    static List<?> storyReelItems(Object reel, Object userSession) { return null; }
    static int carouselIndexFromUfiState(Object ufiState) { return 0; }
    static void invokeAddReelOption(Object menuBuilder, Context context, View.OnClickListener listener,
                                    String label, int iconResId) {}
    static Object voiceMediaFromMessage(Object messageInfo) { return null; }
    static String messageTypeOf(Object messageInfo) { return null; }
    static void initPostOverflowEnum() {}
    static Object createPostOverflowOption(int ordinal, int iconResId) { return null; }
    static void invokeAddPostOverflowOption(Object creator, Object model, ArrayList<?> list,
                                            Object option, CharSequence label) {}

    // --- 1. Stories & Highlights -----------------------------------------------

    /**
     * Called from {@code ReelViewerItemToolbarBinder.bindView}. Adds a 1-tap
     * download icon beside the like button (for other people's stories/highlights)
     * and a matching labeled button in {@code self_toolbar_button_container}
     * (for the user's own stories/highlights). Long-press downloads all stories
     * in the current tray item.
     */
    public static void bindStoryToolbar(Object holder, Object reelItem, Object userSession, Object reel) {
        try {
            if (holder == null) return;
            Object media = reelItem == null ? null : storyItemMedia(reelItem);
            boolean show = isEnabled() && media != null;

            ViewGroup viewerRow = findStoryButtonsContainer(holder);
            ViewGroup selfRow = findSelfStoryButtonsContainer(holder);
            boolean isSelfStory = show && isSelfStory(media, userSession, selfRow);

            if (viewerRow != null) {
                DownloadIconView existing = findDownloadIcon(viewerRow);
                if (!show || isSelfStory) {
                    if (existing != null) viewerRow.removeView(existing);
                } else {
                    DownloadIconView button = existing != null ? existing : createStoryButton(viewerRow);
                    if (button != null) {
                        button.setImageDrawable(downloadIcon(viewerRow.getContext(), Color.WHITE));
                        button.setOnClickListener(v -> downloadMediaAt(v, media, 0));
                        button.setOnLongClickListener(v -> {
                            onStoryLongPress(v, media, userSession, reel);
                            return true;
                        });
                    }
                }
            }

            if (selfRow != null) {
                SelfStoryDownloadTile existingTile = findSelfDownloadTile(selfRow);
                if (!show || !isSelfStory) {
                    if (existingTile != null) selfRow.removeView(existingTile);
                } else {
                    SelfStoryDownloadTile tile = existingTile != null ? existingTile : createSelfStoryButton(selfRow);
                    if (tile != null) {
                        tile.setIconDrawable(downloadIcon(selfRow.getContext(), Color.WHITE));
                        tile.setOnClickListener(v -> downloadMediaAt(v, media, 0));
                        tile.setOnLongClickListener(v -> {
                            onStoryLongPress(v, media, userSession, reel);
                            return true;
                        });
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "bindStoryToolbar failed", t);
        }
    }

    private static boolean isSelfStory(Object media, Object userSession, ViewGroup selfRow) {
        if (media != null && userSession != null) {
            try {
                String myId = EphemeralMedia.sessionUserId(userSession);
                if (myId != null && !myId.isEmpty()) {
                    Object author = MediaExtractor.rawUser(media);
                    String authorId = author == null ? null : MediaExtractor.userIdOf(author);
                    if (authorId != null && !authorId.isEmpty()) {
                        return myId.equals(authorId);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // Fallback when Ephemeral media patch is disabled: inspect self toolbar container visibility.
        if (selfRow != null && selfRow.getParent() instanceof View) {
            return ((View) selfRow.getParent()).getVisibility() == View.VISIBLE;
        }
        return false;
    }

    private static ViewGroup findSelfStoryButtonsContainer(Object holder) {
        try {
            Class<?> cls = holder.getClass();
            for (int pass = 0; pass < 2; pass++) {
                for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                        boolean isView = View.class.isAssignableFrom(field.getType());
                        if ((pass == 0) != isView) continue;
                        if (pass == 1 && isFrameworkClass(field.getType())) continue;
                        field.setAccessible(true);
                        Object value = field.get(holder);
                        if (value == null) continue;
                        ViewGroup hit = pass == 0
                                ? extractSelfStoryContainerFromValue(value)
                                : findSelfStoryContainerInSubHolder(value);
                        if (hit != null) return hit;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "findSelfStoryButtonsContainer failed", t);
        }
        return null;
    }

    private static ViewGroup findSelfStoryContainerInSubHolder(Object subHolder) {
        for (Class<?> c = subHolder.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !View.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    ViewGroup hit = extractSelfStoryContainerFromValue(field.get(subHolder));
                    if (hit != null) return hit;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static ViewGroup extractSelfStoryContainerFromValue(Object value) {
        if (!(value instanceof View)) return null;
        View view = (View) value;
        Context ctx = view.getContext();
        int selfRowId = Hiders.resolveId(ctx, "self_toolbar_button_container");
        if (selfRowId == 0) return null;
        if (view.getId() == selfRowId && view instanceof ViewGroup) {
            return (ViewGroup) view;
        }
        View nested = view.findViewById(selfRowId);
        return nested instanceof ViewGroup ? (ViewGroup) nested : null;
    }

    private static SelfStoryDownloadTile findSelfDownloadTile(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof SelfStoryDownloadTile) return (SelfStoryDownloadTile) child;
        }
        return null;
    }

    private static SelfStoryDownloadTile createSelfStoryButton(ViewGroup selfRow) {
        Context context = selfRow.getContext();
        SelfStoryDownloadTile tile = new SelfStoryDownloadTile(context);
        int menuId = Hiders.resolveId(context, "self_toolbar_menu_button");
        View menuBtn = menuId == 0 ? null : selfRow.findViewById(menuId);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.CENTER_VERTICAL;
        int insertIndex = (menuBtn != null && menuBtn.getParent() == selfRow)
                ? selfRow.indexOfChild(menuBtn)
                : selfRow.getChildCount();
        selfRow.addView(tile, insertIndex, lp);
        return tile;
    }

    private static ViewGroup findStoryButtonsContainer(Object holder) {
        try {
            Class<?> cls = holder.getClass();
            Field cached = STORY_CONTAINER_FIELDS.get(cls);
            if (cached != null) {
                ViewGroup hit = extractStoryContainerFromValue(cached.get(holder));
                if (hit != null) return hit;
            }
            // First scan direct View fields on holder, then 1-level nested sub-holders (e.g. ToolbarHolder).
            for (int pass = 0; pass < 2; pass++) {
                for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                        boolean isView = View.class.isAssignableFrom(field.getType());
                        if ((pass == 0) != isView) continue;
                        if (pass == 1 && isFrameworkClass(field.getType())) continue;
                        field.setAccessible(true);
                        Object value = field.get(holder);
                        if (value == null) continue;
                        ViewGroup hit = pass == 0
                                ? extractStoryContainerFromValue(value)
                                : findStoryContainerInSubHolder(value);
                        if (hit != null) {
                            if (pass == 0) STORY_CONTAINER_FIELDS.put(cls, field);
                            return hit;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "findStoryButtonsContainer failed", t);
        }
        return null;
    }

    private static ViewGroup findStoryContainerInSubHolder(Object subHolder) {
        for (Class<?> c = subHolder.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !View.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    ViewGroup hit = extractStoryContainerFromValue(field.get(subHolder));
                    if (hit != null) return hit;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static ViewGroup extractStoryContainerFromValue(Object value) {
        if (!(value instanceof View)) return null;
        View view = (View) value;
        Context ctx = view.getContext();
        // Resolve toolbar_like_container first: its id is unique to the story viewer toolbar
        // and immune to duplicate toolbar_buttons_container ids in unrelated toolbars.
        int likeId = Hiders.resolveId(ctx, "toolbar_like_container");
        if (likeId != 0) {
            View like = view.getId() == likeId ? view : view.findViewById(likeId);
            if (like != null && like.getParent() instanceof ViewGroup) {
                return (ViewGroup) like.getParent();
            }
        }
        int containerId = Hiders.resolveId(ctx, "toolbar_buttons_container");
        if (containerId != 0) {
            View candidate = view.getId() == containerId ? view : view.findViewById(containerId);
            if (candidate instanceof ViewGroup && !(candidate.getParent() instanceof android.widget.Toolbar)) {
                return resolveStoryButtonRow((ViewGroup) candidate, likeId);
            }
        }
        return null;
    }

    private static ViewGroup resolveStoryButtonRow(ViewGroup container, int likeId) {
        if (likeId != 0) {
            View like = container.findViewById(likeId);
            if (like != null && like.getParent() instanceof ViewGroup) {
                return (ViewGroup) like.getParent();
            }
        }
        return container;
    }

    private static boolean isFrameworkClass(Class<?> cls) {
        String name = cls.getName();
        return name.startsWith("java.") || name.startsWith("android.")
                || name.startsWith("androidx.") || name.startsWith("kotlin.");
    }

    private static DownloadIconView createStoryButton(ViewGroup row) {
        Context context = row.getContext();
        int likeId = Hiders.resolveId(context, "toolbar_like_container");
        View anchor = likeId == 0 ? null : row.findViewById(likeId);
        if (anchor == null || anchor.getParent() != row) {
            anchor = row.getChildCount() > 0 ? row.getChildAt(0) : null;
        }
        if (anchor == null) return null;
        DownloadIconView button = new DownloadIconView(context);
        button.setContentDescription("Download story");
        button.setImageDrawable(downloadIcon(context, Color.WHITE));
        int pad = Settings.dp(context, 10);
        if (anchor.getPaddingLeft() + anchor.getPaddingRight() > 0) {
            button.setPadding(anchor.getPaddingLeft(), anchor.getPaddingTop(),
                    anchor.getPaddingRight(), anchor.getPaddingBottom());
        } else {
            button.setPadding(pad, pad, pad, pad);
        }
        ViewGroup.LayoutParams lp = cloneParams(anchor);
        if (lp.width == 0 || lp.height == 0) {
            int size = Settings.dp(context, 44);
            lp = new LinearLayout.LayoutParams(size, size);
        }
        row.addView(button, row.indexOfChild(anchor), lp);
        return button;
    }

    private static void onStoryLongPress(View anchor, Object currentMedia, Object userSession, Object reel) {
        Activity activity = Activities.forView(anchor);
        if (activity == null) return;
        List<MediaExtractor.MediaItem> all = new ArrayList<>();
        int currentIndex = 0;
        String currentId = null;
        try {
            currentId = MediaExtractor.rawMediaId(currentMedia);
        } catch (Throwable ignored) {}
        try {
            List<?> items = (reel != null && userSession != null) ? storyReelItems(reel, userSession) : null;
            if (items != null) {
                for (Object item : items) {
                    Object m = item == null ? null : storyItemMedia(item);
                    if (m == null) continue;
                    MediaExtractor.MediaItem extracted = MediaExtractor.extractAt(m, 0, Build.VERSION.SDK_INT);
                    if (extracted == null) continue;
                    if (currentId != null && currentId.equals(extracted.mediaId)) {
                        currentIndex = all.size();
                    }
                    all.add(extracted);
                }
            }
        } catch (Throwable ignored) {}

        if (all.size() <= 1) {
            downloadMediaAt(anchor, currentMedia, 0);
            return;
        }
        showMultiItemDialog(activity, "Download stories", "story", "stories", currentIndex, all);
    }

    // --- 2. Posts & Carousels (Inline UFI button + ⋯ overflow fallback) --------

    /**
     * Called from the feed/profile UFI row binder. Inserts a 1-tap download
     * icon right beside {@code row_feed_button_save}.
     */
    public static void bindFeedActionBar(View rootView, Object media, Object ufiState) {
        try {
            if (rootView == null) return;
            Context context = rootView.getContext();
            int saveId = Hiders.resolveId(context, "row_feed_button_save");
            View saveButton = saveId == 0 ? null : rootView.findViewById(saveId);
            if (saveButton == null || !(saveButton.getParent() instanceof ViewGroup)) return;
            ViewGroup bar = (ViewGroup) saveButton.getParent();
            // Litho hosts reject hand-added views.
            if (bar.getClass().getName().startsWith("com.facebook.litho.")) return;

            DownloadIconView existing = findDownloadIcon(bar);
            if (!isEnabled() || media == null) {
                if (existing != null) bar.removeView(existing);
                return;
            }
            DownloadIconView button = existing != null ? existing : createFeedButton(bar, saveButton);
            button.setImageDrawable(downloadIcon(context, iconColor(saveButton)));
            if (saveButton instanceof ImageView && ((ImageView) saveButton).getColorFilter() != null) {
                button.setColorFilter(((ImageView) saveButton).getColorFilter());
            } else {
                button.clearColorFilter();
            }
            button.setOnClickListener(v -> {
                int idx = safeCarouselIndex(ufiState);
                downloadMediaAt(v, media, idx);
            });
            button.setOnLongClickListener(v -> {
                int idx = safeCarouselIndex(ufiState);
                onCarouselOrSingle(Activities.forView(v), media, idx);
                return true;
            });
        } catch (Throwable t) {
            Log.w(TAG, "bindFeedActionBar failed", t);
        }
    }

    private static DownloadIconView createFeedButton(ViewGroup bar, View saveButton) {
        Context context = bar.getContext();
        DownloadIconView button = new DownloadIconView(context);
        button.setContentDescription("Download media");
        button.setImageDrawable(downloadIcon(context, iconColor(saveButton)));
        button.setPadding(saveButton.getPaddingLeft(), saveButton.getPaddingTop(),
                saveButton.getPaddingRight(), saveButton.getPaddingBottom());
        bar.addView(button, bar.indexOfChild(saveButton), cloneParams(saveButton));
        return button;
    }

    /** Appends our custom Download option to {@code MediaOption$Option.$VALUES}. */
    public static Object[] appendPostOverflowEnum(Object[] original) {
        if (original == null) return null;
        try {
            Context app = Config.getAppContext();
            int iconId = app == null ? 0 : downloadDrawableId(app);
            Object option = createPostOverflowOption(original.length, iconId);
            if (option == null) return original;
            sDownloadMenuOption = option;
            Object[] expanded = (Object[]) java.lang.reflect.Array.newInstance(
                    original.getClass().getComponentType(), original.length + 1);
            System.arraycopy(original, 0, expanded, 0, original.length);
            expanded[original.length] = option;
            return expanded;
        } catch (Throwable t) {
            return original;
        }
    }

    /** Injects the "Download" row into the Post ⋯ overflow menu. */
    public static void addPostOverflowOption(Object creator, Object model, ArrayList<?> list) {
        try {
            if (!isEnabled() || creator == null || list == null) return;
            if (sDownloadMenuOption == null) initPostOverflowEnum();
            if (sDownloadMenuOption == null) return;
            ensureOverflowOptionIcon();
            invokeAddPostOverflowOption(creator, model, list, sDownloadMenuOption, "Download");
        } catch (Throwable t) {
            Log.w(TAG, "addPostOverflowOption failed", t);
        }
    }

    /** Ensures FEUR_DOWNLOAD survives Instagram's simplified Post ⋯ overflow whitelist. */
    public static List<?> includePostOverflowOption(List<?> list) {
        try {
            if (list == null || !isEnabled()) return list;
            if (sDownloadMenuOption == null) initPostOverflowEnum();
            if (sDownloadMenuOption == null) return list;
            ensureOverflowOptionIcon();
            if (list.contains(sDownloadMenuOption)) return list;
            ArrayList<Object> out = new ArrayList<>(list.size() + 1);
            out.add(sDownloadMenuOption);
            out.addAll(list);
            return out;
        } catch (Throwable t) {
            return list;
        }
    }

    /** Backfills the drawable res id on our synthetic enum if <clinit> ran before Config.init(). */
    private static void ensureOverflowOptionIcon() {
        if (sOverflowIconFixed || sDownloadMenuOption == null) return;
        Context app = Config.getAppContext();
        if (app == null) return;
        int iconId = downloadDrawableId(app);
        if (iconId == 0) return;
        try {
            for (Field f : sDownloadMenuOption.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType() != int.class) continue;
                f.setAccessible(true);
                if (f.getInt(sDownloadMenuOption) == 0) {
                    f.setInt(sDownloadMenuOption, iconId);
                }
            }
            sOverflowIconFixed = true;
        } catch (Throwable ignored) {
        }
    }

    public static boolean isDownloadMenuOption(Object option) {
        return option != null && option == sDownloadMenuOption;
    }

    public static void onPostOverflowDownload(Context context, Object media, int carouselIndex) {
        try {
            if (!isEnabled() || media == null) return;
            Activity activity = Activities.forContext(context);
            onCarouselOrSingle(activity != null ? activity : context, media, Math.max(0, carouselIndex));
        } catch (Throwable t) {
            Log.w(TAG, "onPostOverflowDownload failed", t);
        }
    }

    // --- 3. Reels (⋯ Overflow Menu) --------------------------------------------

    public static void enterReelMenu(Context context, Object mediaOrItem, int carouselIndex) {
        try {
            if (!isEnabled() || context == null || mediaOrItem == null) {
                PENDING_REEL_MENU.remove();
                return;
            }
            PENDING_REEL_MENU.set(new PendingReelMenu(context, mediaOrItem, Math.max(0, carouselIndex)));
        } catch (Throwable ignored) {
        }
    }

    public static void onReelMenuCreated(Object menuBuilder) {
        try {
            PendingReelMenu pending = PENDING_REEL_MENU.get();
            if (pending == null || menuBuilder == null) return;
            PENDING_REEL_MENU.remove();
            addReelOverflowOption(pending.context, menuBuilder, pending.mediaOrItem, pending.carouselIndex);
        } catch (Throwable t) {
            Log.w(TAG, "onReelMenuCreated failed", t);
        }
    }

    public static void exitReelMenu() {
        PENDING_REEL_MENU.remove();
    }

    public static void addReelOverflowOption(Context context, Object menuBuilder, Object mediaOrItem, int carouselIndex) {
        try {
            if (!isEnabled() || context == null || menuBuilder == null || mediaOrItem == null) return;
            Object resolvedMedia = MediaExtractor.isMedia(mediaOrItem)
                    ? mediaOrItem
                    : MediaExtractor.findMedia(mediaOrItem);
            if (resolvedMedia == null) return;
            final Object targetMedia = resolvedMedia;
            int iconId = downloadDrawableId(context);
            View.OnClickListener listener = v -> {
                Context target = Activities.forContext(context);
                onCarouselOrSingle(target != null ? target : context, targetMedia, Math.max(0, carouselIndex));
            };
            invokeAddReelOption(menuBuilder, context, listener, "Download", iconId);
        } catch (Throwable t) {
            Log.w(TAG, "addReelOverflowOption failed", t);
        }
    }

    // --- 4. Direct Messages (Long-Press Save + Voice Notes) --------------------

    /**
     * Called at the start of Instagram's {@code DirectThreadMediaSaver}.
     * Returns {@code true} when FeurStagram handled the download (voice notes,
     * high-res media/raven_media), or {@code false} to let Instagram's native
     * saver proceed (e.g. {@code xma_collage} or when downloads are disabled).
     */
    public static boolean onDirectSave(Context context, Object messageInfo) {
        if (!isEnabled() || context == null || messageInfo == null) return false;
        try {
            String type = null;
            try {
                type = messageTypeOf(messageInfo);
            } catch (Throwable ignored) {}

            // Voice notes: Instagram's native saver does not support audio messages.
            Object voiceMedia = null;
            try {
                voiceMedia = voiceMediaFromMessage(messageInfo);
            } catch (Throwable ignored) {}
            if ("voice_media".equals(type) || voiceMedia != null) {
                MediaExtractor.MediaItem audio = MediaExtractor.extractVoiceAudio(voiceMedia, "dm");
                if (audio != null) {
                    MediaDownloader.downloadOne(context, audio);
                    return true;
                }
            }

            // Photos, videos and view-once (raven_media): extract full-resolution Media when available.
            if ("media".equals(type) || "raven_media".equals(type) || type == null) {
                Object media = MediaExtractor.findMedia(messageInfo);
                if (media != null) {
                    MediaExtractor.MediaItem item = MediaExtractor.extractAt(media, 0, Build.VERSION.SDK_INT);
                    if (item != null) {
                        MediaDownloader.downloadOne(context, item);
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // --- 5. Full-Screen View-Once Viewer Overlay -------------------------------

    private static WeakReference<VisualOverlay> sVisualOverlay = new WeakReference<>(null);

    /**
     * Attaches a discreet monochrome download button over
     * {@code DirectVisualMessageViewerController} so view-once photos and videos
     * can always be downloaded directly — even when Ghost mode's
     * "Keep view-once media" toggle is off.
     */
    public static void attachVisualViewerButton(Object viewerController, Object visualItem) {
        if (!isEnabled()) return;
        try {
            Object media = MediaExtractor.findMedia(visualItem);
            if (media == null) media = MediaExtractor.findMedia(viewerController);
            if (media == null) return;
            final Object targetMedia = media;
            final Activity activity = findControllerActivity(viewerController);
            final View anchorView = findControllerView(viewerController);
            if (activity == null) return;
            MAIN.post(() -> showVisualOverlay(activity, anchorView, targetMedia));
        } catch (Throwable ignored) {
        }
    }

    private static void showVisualOverlay(Activity activity, View anchorView, Object media) {
        try {
            if (!Activities.isUsable(activity) || activity.getWindow() == null) return;
            View decor = activity.getWindow().getDecorView();
            if (!(decor instanceof ViewGroup)) return;
            ViewGroup root = (ViewGroup) decor;

            VisualOverlay existing = null;
            for (int i = 0; i < root.getChildCount(); i++) {
                if (root.getChildAt(i) instanceof VisualOverlay) {
                    existing = (VisualOverlay) root.getChildAt(i);
                    break;
                }
            }
            if (existing == null) {
                existing = new VisualOverlay(activity);
                root.addView(existing, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                sVisualOverlay = new WeakReference<>(existing);
            }
            existing.bind(activity, anchorView, media);
        } catch (Throwable ignored) {
        }
    }

    private static View findControllerView(Object controller) {
        if (controller == null) return null;
        for (Class<?> c = controller.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(controller);
                    if (value instanceof View) {
                        View v = (View) value;
                        if (v.isAttachedToWindow()) return v;
                    }
                } catch (Throwable ignored) {}
            }
        }
        for (Class<?> c = controller.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(controller);
                    if (value == null) continue;
                    if (value instanceof View) return (View) value;
                    if (value.getClass().getName().contains("Fragment")) {
                        Object v = value.getClass().getMethod("getView").invoke(value);
                        if (v instanceof View) return (View) v;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Activity findControllerActivity(Object controller) {
        if (controller != null) {
            for (Class<?> c = controller.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) continue;
                    if (Activity.class.isAssignableFrom(field.getType())) {
                        try {
                            field.setAccessible(true);
                            Activity a = (Activity) field.get(controller);
                            if (Activities.isUsable(a)) return a;
                        } catch (Throwable ignored) {}
                    }
                }
            }
        }
        return Activities.latest();
    }

    private static final class VisualOverlay extends FrameLayout {
        private final ImageView button;
        private int topInset;
        private int rightInset;
        private WeakReference<View> watchedAnchor = new WeakReference<>(null);
        private final OnAttachStateChangeListener anchorDetachListener = new OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) {
                v.removeOnAttachStateChangeListener(this);
                detachSelf();
            }
        };

        VisualOverlay(Context context) {
            super(context);
            button = new ImageView(context);
            button.setScaleType(ImageView.ScaleType.CENTER);
            button.setContentDescription("Download view-once media");
            button.setImageDrawable(downloadIcon(context, Color.WHITE));
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(0xCC1B1B1B);
            bg.setStroke(Settings.dp(context, 1), 0x4DFFFFFF);
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(Settings.RIPPLE), bg, null));
            button.setElevation(Settings.dp(context, 4));
            int size = Settings.dp(context, 42);
            LayoutParams lp = new LayoutParams(size, size, Gravity.TOP | Gravity.END);
            addView(button, lp);
            applyPosition();
        }

        void bind(Activity activity, View anchorView, Object media) {
            setVisibility(VISIBLE);
            button.setOnClickListener(v -> downloadMediaAt(activity, media, 0));
            View prev = watchedAnchor.get();
            if (prev != null && prev != anchorView) {
                prev.removeOnAttachStateChangeListener(anchorDetachListener);
            }
            if (anchorView != null && anchorView != prev) {
                watchedAnchor = new WeakReference<>(anchorView);
                anchorView.addOnAttachStateChangeListener(anchorDetachListener);
            }
        }

        private void detachSelf() {
            if (getParent() instanceof ViewGroup) {
                ((ViewGroup) getParent()).removeView(this);
            }
        }

        @Override
        public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                topInset = bars.top;
                rightInset = bars.right;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                rightInset = insets.getSystemWindowInsetRight();
            }
            applyPosition();
            return insets;
        }

        private void applyPosition() {
            Context context = getContext();
            int status = topInset > 0 ? topInset : Settings.statusBarHeight(context);
            LayoutParams lp = (LayoutParams) button.getLayoutParams();
            // Sit cleanly to the left of Instagram's top-right close button.
            lp.topMargin = status + Settings.dp(context, 14);
            lp.rightMargin = rightInset + Settings.dp(context, 60);
            button.setLayoutParams(lp);
        }
    }

    // --- Shared download dispatch & M3 multi-item sheet ------------------------

    private static void downloadMediaAt(View anchor, Object media, int index) {
        Activity activity = Activities.forView(anchor);
        downloadMediaAt(activity != null ? activity : anchor.getContext(), media, index);
    }

    private static void downloadMediaAt(Context context, Object media, int index) {
        if (context == null || media == null) return;
        MediaExtractor.MediaItem item = MediaExtractor.extractAt(media, index, Build.VERSION.SDK_INT);
        if (item == null) {
            Toast.makeText(context.getApplicationContext(), "Nothing downloadable found", Toast.LENGTH_SHORT).show();
            return;
        }
        MediaDownloader.downloadOne(context, item);
    }

    private static void onCarouselOrSingle(Context context, Object media, int index) {
        if (context == null || media == null) return;
        List<MediaExtractor.MediaItem> all = MediaExtractor.extractAll(media, Build.VERSION.SDK_INT);
        if (all.isEmpty()) {
            Toast.makeText(context.getApplicationContext(), "Nothing downloadable found", Toast.LENGTH_SHORT).show();
            return;
        }
        if (all.size() == 1) {
            MediaDownloader.downloadOne(context, all.get(0));
            return;
        }
        Activity activity = Activities.forContext(context);
        if (activity == null) {
            MediaDownloader.downloadBatch(context, all);
            return;
        }
        int safeIndex = Math.max(0, Math.min(index, all.size() - 1));
        showMultiItemDialog(activity, "Download carousel", "slide", "slides", safeIndex, all);
    }

    /**
     * Compact Material 3 Expressive monochrome card matching FeurStagram's own
     * confirmation dialogs: download just the active item or the full batch.
     */
    private static void showMultiItemDialog(Activity activity, String titleText, String singular,
                                            String plural, int currentIndex,
                                            List<MediaExtractor.MediaItem> all) {
        try {
            Dialog dialog = new Dialog(activity);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            FrameLayout frame = Settings.cardFrame(activity);
            LinearLayout card = Settings.addCard(activity, frame);

            TextView title = new TextView(activity);
            title.setText(titleText);
            Settings.titleLarge(title);
            card.addView(title);

            TextView subtitle = new TextView(activity);
            subtitle.setText("Currently viewing " + singular + " " + (currentIndex + 1) + " of " + all.size() + ".");
            Settings.body(subtitle);
            subtitle.setPadding(0, Settings.dp(activity, 8), 0, 0);
            card.addView(subtitle);

            Button currentBtn = Settings.makeButton(activity,
                    "Download this " + singular, Settings.PRIMARY, Settings.ON_PRIMARY, true);
            currentBtn.setOnClickListener(v -> {
                dialog.dismiss();
                MediaDownloader.downloadOne(activity, all.get(currentIndex));
            });
            card.addView(currentBtn, Settings.stackedButtonParams(activity, 20));

            Button allBtn = Settings.makeButton(activity,
                    "Download all " + all.size() + " " + plural,
                    Settings.SURFACE_CONTAINER_HIGH, Settings.ON_SURFACE, true);
            allBtn.setOnClickListener(v -> {
                dialog.dismiss();
                MediaDownloader.downloadBatch(activity, all);
            });
            card.addView(allBtn, Settings.stackedButtonParams(activity, 10));

            Button cancel = Settings.makeButton(activity, "Cancel", 0, Settings.ON_SURFACE, false);
            cancel.setBackground(Settings.outlined(activity, Settings.OUTLINE_VARIANT));
            cancel.setOnClickListener(v -> dialog.dismiss());
            card.addView(cancel, Settings.stackedButtonParams(activity, 10));

            dialog.setContentView(frame);
            dialog.setCanceledOnTouchOutside(true);
            Settings.styleWindow(dialog, 0, 0.6f);
            dialog.show();
        } catch (Throwable ignored) {
            MediaDownloader.downloadOne(activity, all.get(currentIndex));
        }
    }

    // --- Helpers ---------------------------------------------------------------

    private static int safeCarouselIndex(Object ufiState) {
        try {
            return Math.max(0, carouselIndexFromUfiState(ufiState));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static DownloadIconView findDownloadIcon(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof DownloadIconView) return (DownloadIconView) child;
        }
        return null;
    }

    private static int iconColor(View sibling) {
        if (sibling instanceof ImageView) {
            ColorStateList tint = ((ImageView) sibling).getImageTintList();
            if (tint != null) {
                int c = tint.getDefaultColor();
                if ((c >>> 24) > 0) return c;
            }
        }
        Context ctx = sibling.getContext();
        try {
            TypedValue tv = new TypedValue();
            int igdsAttr = ctx.getResources().getIdentifier("igds_color_primary_icon", "attr", ctx.getPackageName());
            if (igdsAttr == 0) igdsAttr = ctx.getResources().getIdentifier("igds_color_primary_icon", "attr", "com.instagram.android");
            if (igdsAttr != 0 && ctx.getTheme().resolveAttribute(igdsAttr, tv, true)) {
                int c = tv.resourceId != 0 ? ctx.getColor(tv.resourceId) : tv.data;
                if ((c >>> 24) > 0) return c;
            }
            if (ctx.getTheme().resolveAttribute(android.R.attr.textColorPrimary, tv, true)) {
                int c = tv.resourceId != 0 ? ctx.getColor(tv.resourceId) : tv.data;
                if ((c >>> 24) > 0) return c;
            }
        } catch (Throwable ignored) {
        }
        int night = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_NO ? 0xFF000000 : 0xFFFFFFFF;
    }

    private static ViewGroup.LayoutParams cloneParams(View anchor) {
        ViewGroup.LayoutParams lp = anchor.getLayoutParams();
        if (lp instanceof LinearLayout.LayoutParams) return new LinearLayout.LayoutParams((LinearLayout.LayoutParams) lp);
        if (lp instanceof ViewGroup.MarginLayoutParams) return new ViewGroup.MarginLayoutParams((ViewGroup.MarginLayoutParams) lp);
        if (lp != null) return new ViewGroup.LayoutParams(lp.width, lp.height);
        return new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static int downloadDrawableId(Context context) {
        android.content.res.Resources res = context.getResources();
        String[] names = {
                "instagram_download_pano_outline_24",
                "instagram_download_outline_24",
                "instagram_arrow_down_pano_outline_24",
        };
        for (String name : names) {
            int id = res.getIdentifier(name, "drawable", context.getPackageName());
            if (id == 0) id = res.getIdentifier(name, "drawable", "com.instagram.android");
            if (id != 0) return id;
        }
        return 0;
    }

    private static Drawable downloadIcon(Context context, int tint) {
        Drawable nativeIcon = Settings.igIcon(context, tint,
                "instagram_download_pano_outline_24",
                "instagram_download_outline_24");
        return nativeIcon != null ? nativeIcon : new FallbackDownloadIcon(tint);
    }

    /** Recognised by class rather than View.setTag (Instagram owns view tags). */
    private static final class DownloadIconView extends ImageView {
        DownloadIconView(Context context) {
            super(context);
            setScaleType(ScaleType.CENTER_INSIDE);
            setClickable(true);
            setFocusable(true);
        }
    }

    /** Labeled icon tile matching Instagram's self-story/highlight bottom toolbar buttons. */
    private static final class SelfStoryDownloadTile extends LinearLayout {
        private final ImageView icon;

        SelfStoryDownloadTile(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setClickable(true);
            setFocusable(true);
            setContentDescription("Download story");
            int hPad = Settings.dp(context, 8);
            setPadding(hPad, 0, hPad, 0);
            setMinimumWidth(Settings.dp(context, 60));

            icon = new ImageView(context);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            int iconPad = Settings.dp(context, 12);
            icon.setPadding(iconPad, iconPad, iconPad, iconPad);
            int box = Settings.dp(context, 48);
            addView(icon, new LayoutParams(box, box));

            TextView label = new TextView(context);
            label.setText("Download");
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            label.setMaxLines(1);
            label.setGravity(Gravity.CENTER);
            LayoutParams labelLp = new LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            labelLp.topMargin = Settings.dp(context, 1);
            addView(label, labelLp);
        }

        void setIconDrawable(Drawable drawable) {
            icon.setImageDrawable(drawable);
        }
    }

    /** Vector arrow-into-tray fallback drawn on Instagram's 24-unit grid with 2-unit stroke. */
    private static final class FallbackDownloadIcon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        FallbackDownloadIcon(int color) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float u = Math.min(b.width(), b.height()) / 24f;
            float ox = b.left + (b.width() - 24f * u) / 2f;
            float oy = b.top + (b.height() - 24f * u) / 2f;
            paint.setStrokeWidth(2f * u);
            path.reset();
            // Vertical shaft
            path.moveTo(ox + 12f * u, oy + 4f * u);
            path.lineTo(ox + 12f * u, oy + 15f * u);
            // Arrowhead
            path.moveTo(ox + 7.5f * u, oy + 11f * u);
            path.lineTo(ox + 12f * u, oy + 15.5f * u);
            path.lineTo(ox + 16.5f * u, oy + 11f * u);
            // Tray
            path.moveTo(ox + 4.5f * u, oy + 16.5f * u);
            path.lineTo(ox + 4.5f * u, oy + 19.5f * u);
            path.lineTo(ox + 19.5f * u, oy + 19.5f * u);
            path.lineTo(ox + 19.5f * u, oy + 16.5f * u);
            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public int getIntrinsicWidth() { return 24; }
        @Override public int getIntrinsicHeight() { return 24; }
    }
}
