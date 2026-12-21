package com.feurstagram.extension;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asynchronous media downloader backed by {@link MediaStore} (zero storage
 * permissions required on Android 10+). Supports direct photos, progressive
 * videos, 1080p+ DASH video+audio remuxing via {@link DashMuxer}, and voice notes.
 */
public final class MediaDownloader {

    private static final String FOLDER = "FeurStagram";
    private static final String CHANNEL_ID = "feurstagram_downloads";
    private static final int NOTIFICATION_ID = 0x4645_5553;
    private static final String USER_AGENT = "Instagram Android";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FeurStagram-download");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private MediaDownloader() {}

    public static void downloadOne(Context context, MediaExtractor.MediaItem item) {
        if (context == null || item == null) return;
        downloadBatch(context, Collections.singletonList(item));
    }

    public static void downloadBatch(Context context, List<MediaExtractor.MediaItem> items) {
        if (context == null || items == null || items.isEmpty()) return;
        final Context app = context.getApplicationContext();
        final int total = items.size();
        toast(app, total == 1 ? "Downloading…" : "Downloading " + total + " items…");
        EXECUTOR.execute(() -> runBatch(app, items));
    }

    private static void runBatch(Context app, List<MediaExtractor.MediaItem> items) {
        int total = items.size();
        int succeeded = 0;
        for (int i = 0; i < total; i++) {
            MediaExtractor.MediaItem item = items.get(i);
            notifyProgress(app, i + 1, total);
            try {
                if (downloadSingle(app, item)) succeeded++;
            } catch (Throwable ignored) {
                // Continue with remaining carousel/story items.
            }
        }
        clearNotification(app);
        if (succeeded == total) {
            toast(app, total == 1 ? "Saved to gallery" : "Saved " + succeeded + " items");
        } else if (succeeded > 0) {
            toast(app, "Saved " + succeeded + " of " + total + " items");
        } else {
            toast(app, "Download failed");
        }
    }

    private static boolean downloadSingle(Context app, MediaExtractor.MediaItem item) throws IOException {
        File cacheDir = app.getCacheDir();
        if (cacheDir == null) return false;
        long now = System.currentTimeMillis();

        if (item.kind == MediaExtractor.Kind.VIDEO && item.audioUrl != null) {
            File vTmp = File.createTempFile("feur_v_", ".mp4", cacheDir);
            File aTmp = File.createTempFile("feur_a_", ".m4a", cacheDir);
            File outTmp = File.createTempFile("feur_mux_", ".mp4", cacheDir);
            try {
                fetchToFile(item.primaryUrl, vTmp);
                fetchToFile(item.audioUrl, aTmp);
                DashMuxer.mux(vTmp, aTmp, outTmp);
                if (outTmp.length() > 0) {
                    String name = MediaUrls.fileName(item.username, item.mediaId,
                            item.slideIndex, item.totalSlides, now, ".mp4");
                    saveToGallery(app, outTmp, name, "video/mp4", MediaExtractor.Kind.VIDEO, item.username);
                    return true;
                }
            } catch (Throwable dashError) {
                if (item.fallbackUrl == null || item.fallbackUrl.isEmpty()) {
                    return false;
                }
                // Fall back seamlessly to progressive MP4 below.
            } finally {
                deleteQuietly(vTmp);
                deleteQuietly(aTmp);
                deleteQuietly(outTmp);
            }
            return downloadDirect(app, item.fallbackUrl, MediaExtractor.Kind.VIDEO, item, now);
        }

        return downloadDirect(app, item.primaryUrl, item.kind, item, now);
    }

    private static boolean downloadDirect(Context app, String url, MediaExtractor.Kind kind,
                                          MediaExtractor.MediaItem item, long now) throws IOException {
        if (url == null || url.isEmpty()) return false;
        File tmp = File.createTempFile("feur_dl_", ".tmp", app.getCacheDir());
        try {
            String contentType = fetchToFile(url, tmp);
            if (tmp.length() <= 0) return false;
            String mime = resolveMime(kind, contentType, url);
            String ext = extensionFor(kind, mime);
            String name = MediaUrls.fileName(item.username, item.mediaId,
                    item.slideIndex, item.totalSlides, now, ext);
            saveToGallery(app, tmp, name, mime, kind, item.username);
            return true;
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static String fetchToFile(String urlString, File dest) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            String contentType = conn.getContentType();
            byte[] buf = new byte[65_536];
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(dest)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            return contentType;
        } finally {
            conn.disconnect();
        }
    }

    private static void saveToGallery(Context app, File source, String displayName, String mimeType,
                                      MediaExtractor.Kind kind, String username) throws IOException {
        String baseDir = baseDirectoryFor(kind);
        String relativePath = baseDir + "/" + FOLDER;
        if (Config.isDownloadByUser() && username != null && !username.isEmpty()) {
            relativePath = relativePath + "/" + MediaUrls.safeToken(username, "other");
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = app.getContentResolver();
            Uri collection = collectionUriFor(kind);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri target = resolver.insert(collection, values);
            if (target == null) throw new IOException("MediaStore insert returned null");
            try {
                try (InputStream in = new FileInputStream(source);
                     OutputStream out = resolver.openOutputStream(target)) {
                    if (out == null) throw new IOException("MediaStore output stream null");
                    copy(in, out);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(target, done, null, null);
            } catch (IOException | RuntimeException e) {
                try { resolver.delete(target, null, null); } catch (Throwable ignored) {}
                throw e;
            }
            return;
        }

        // Legacy fallback for Android 8-9.
        @SuppressWarnings("deprecation")
        File root = Environment.getExternalStoragePublicDirectory(baseDir);
        File dir = new File(root, FOLDER);
        if (Config.isDownloadByUser() && username != null && !username.isEmpty()) {
            dir = new File(dir, MediaUrls.safeToken(username, "other"));
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create download directory");
        }
        File target = uniqueFile(dir, displayName);
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(target)) {
            copy(in, out);
        }
        MediaScannerConnection.scanFile(app, new String[]{target.getAbsolutePath()},
                new String[]{mimeType}, null);
    }

    private static Uri collectionUriFor(MediaExtractor.Kind kind) {
        if (kind == MediaExtractor.Kind.VIDEO) {
            return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        if (kind == MediaExtractor.Kind.AUDIO) {
            return MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        }
        return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    private static String baseDirectoryFor(MediaExtractor.Kind kind) {
        if (kind == MediaExtractor.Kind.VIDEO) return Environment.DIRECTORY_MOVIES;
        if (kind == MediaExtractor.Kind.AUDIO) return Environment.DIRECTORY_MUSIC;
        return Environment.DIRECTORY_PICTURES;
    }

    private static String resolveMime(MediaExtractor.Kind kind, String contentType, String url) {
        String lower = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (kind == MediaExtractor.Kind.VIDEO) return "video/mp4";
        if (kind == MediaExtractor.Kind.AUDIO) {
            if (lower.contains("mpeg")) return "audio/mpeg";
            if (lower.contains("ogg")) return "audio/ogg";
            return "audio/mp4";
        }
        if (lower.contains("webp") || (url != null && url.toLowerCase(Locale.ROOT).contains(".webp"))) {
            return "image/webp";
        }
        if (lower.contains("png")) return "image/png";
        return "image/jpeg";
    }

    private static String extensionFor(MediaExtractor.Kind kind, String mime) {
        if (kind == MediaExtractor.Kind.VIDEO) return ".mp4";
        if (kind == MediaExtractor.Kind.AUDIO) {
            if ("audio/mpeg".equals(mime)) return ".mp3";
            if ("audio/ogg".equals(mime)) return ".ogg";
            return ".m4a";
        }
        if ("image/webp".equals(mime)) return ".webp";
        if ("image/png".equals(mime)) return ".png";
        return ".jpg";
    }

    private static File uniqueFile(File dir, String displayName) {
        File candidate = new File(dir, displayName);
        if (!candidate.exists()) return candidate;
        int dot = displayName.lastIndexOf('.');
        String stem = dot > 0 ? displayName.substring(0, dot) : displayName;
        String ext = dot > 0 ? displayName.substring(dot) : "";
        for (int n = 1; n < 1000; n++) {
            candidate = new File(dir, stem + "_" + n + ext);
            if (!candidate.exists()) return candidate;
        }
        return candidate;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65_536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) {
            try { file.delete(); } catch (Throwable ignored) {}
        }
    }

    private static void toast(Context app, String text) {
        MAIN.post(() -> {
            try {
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        });
    }

    private static void notifyProgress(Context app, int current, int total) {
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "FeurStagram downloads", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                manager.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(app, CHANNEL_ID)
                    : new Notification.Builder(app);
            String subtitle = total > 1 ? "Item " + current + " of " + total : "Saving to gallery…";
            b.setContentTitle("Downloading media")
                    .setContentText(subtitle)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setProgress(total, current - 1, total == 1);
            manager.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {
            // Notifications may be denied on Android 13+; downloads still run.
        }
    }

    private static void clearNotification(Context app) {
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(NOTIFICATION_ID);
        } catch (Throwable ignored) {}
    }
}
