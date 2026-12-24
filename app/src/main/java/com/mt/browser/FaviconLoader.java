package com.mt.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loads site icons for bookmark tiles, history rows and the tab strip.
 *
 * <p>Icons are resolved from an in-memory LRU, then from a per-host disk cache
 * under {@code filesDir/favicons}, then from Google's favicon service. A single
 * background load per host is shared by every waiting {@link ImageView}, and a
 * cached letter tile is shown immediately while the real icon is fetched.
 */
public final class FaviconLoader {

    private static final String SERVICE =
            "https://www.google.com/s2/favicons?sz=64&domain=";
    private static final int MEMORY_CACHE_KB = 4 * 1024;
    private static final int TILE_CACHE_KB = 512;
    private static final int TILE_SIZE = 64;

    private final Context appContext;
    private final File diskDir;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** host -> image views waiting for that host's icon. */
    private final ConcurrentHashMap<String, List<Waiter>> pending = new ConcurrentHashMap<>();
    /** Hosts whose icon could not be loaded; avoids repeated network attempts per session. */
    private final Set<String> missing = java.util.Collections.synchronizedSet(new HashSet<>());

    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(MEMORY_CACHE_KB) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    private final LruCache<String, Bitmap> letterTiles = new LruCache<String, Bitmap>(TILE_CACHE_KB) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull Bitmap value) {
            return Math.max(1, value.getByteCount() / 1024);
        }
    };

    private static final class Waiter {
        final ImageView target;
        final String host;

        Waiter(@NonNull ImageView target, @NonNull String host) {
            this.target = target;
            this.host = host;
        }
    }

    public FaviconLoader(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
        this.diskDir = new File(appContext.getFilesDir(), "favicons");
    }

    /**
     * Starts loading the icon for {@code pageUrl} into {@code target}. A letter
     * tile is shown immediately; the real icon replaces it when available. The
     * view is tagged with the host so a recycled view never receives a stale icon.
     */
    public void load(@NonNull String pageUrl, @NonNull ImageView target, int fallbackRes) {
        String host = hostOf(pageUrl);
        target.setTag(R.id.favicon_tag, host);
        if (host.isEmpty()) {
            target.setImageResource(fallbackRes);
            return;
        }

        Bitmap cached = cache.get(host);
        if (cached != null) {
            target.setImageBitmap(cached);
            return;
        }

        target.setImageBitmap(letterTile(pageUrl, target));

        if (missing.contains(host)) {
            return;
        }

        boolean startLoad = false;
        synchronized (pending) {
            List<Waiter> waiters = pending.get(host);
            if (waiters == null) {
                waiters = new ArrayList<>();
                pending.put(host, waiters);
                startLoad = true;
            }
            waiters.add(new Waiter(target, host));
        }
        if (startLoad) {
            executor.execute(() -> loadInBackground(host));
        }
    }

    private void loadInBackground(@NonNull String host) {
        Bitmap bitmap = readDisk(host);
        if (bitmap == null) {
            bitmap = download(host);
            if (bitmap != null) {
                writeDisk(host, bitmap);
            }
        }

        List<Waiter> waiters;
        synchronized (pending) {
            waiters = pending.remove(host);
            if (bitmap == null) {
                missing.add(host);
            }
        }
        if (bitmap == null) {
            return;
        }

        cache.put(host, bitmap);
        final Bitmap result = bitmap;
        final List<Waiter> toNotify = waiters == null ? new ArrayList<>() : waiters;
        mainHandler.post(() -> {
            for (Waiter waiter : toNotify) {
                if (host.equals(waiter.target.getTag(R.id.favicon_tag))) {
                    waiter.target.setImageBitmap(result);
                }
            }
        });
    }

    @Nullable
    private Bitmap readDisk(@NonNull String host) {
        ensureDiskDir();
        File file = new File(diskDir, fileName(host));
        if (!file.isFile()) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            return BitmapFactory.decodeStream(in);
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                    // Nothing to do.
                }
            }
        }
    }

    private void writeDisk(@NonNull String host, @NonNull Bitmap bitmap) {
        ensureDiskDir();
        File target = new File(diskDir, fileName(host));
        File temp = new File(diskDir, fileName(host) + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(temp);
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            out.flush();
            out.close();
            out = null;
            if (!temp.renameTo(target)) {
                // Some file systems refuse to overwrite; retry after deleting.
                if (target.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                }
                //noinspection ResultOfMethodCallIgnored
                temp.renameTo(target);
            }
        } catch (Exception ignored) {
            // A failed cache write is harmless.
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                    // Nothing to do.
                }
            }
            if (temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    private void ensureDiskDir() {
        if (!diskDir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            diskDir.mkdirs();
        }
    }

    @Nullable
    private static Bitmap download(@NonNull String host) {
        HttpURLConnection connection = null;
        InputStream in = null;
        try {
            String url = SERVICE + URLEncoder.encode(host, "UTF-8");
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(8000);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            in = connection.getInputStream();
            return BitmapFactory.decodeStream(in);
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                    // Nothing to do.
                }
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    @NonNull
    private Bitmap letterTile(@NonNull String pageUrl, @NonNull ImageView target) {
        String name = cleanNameForTile(pageUrl);
        String letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT);
        int background = target.getContext().getColor(android.R.color.darker_gray);
        int foreground = target.getContext().getColor(android.R.color.white);
        String key = letter + "|" + TILE_SIZE + "|" + background + "|" + foreground;

        Bitmap tile = letterTiles.get(key);
        if (tile == null) {
            tile = generateLetterTile(letter, TILE_SIZE, background, foreground);
            letterTiles.put(key, tile);
        }
        return tile;
    }

    /**
     * Generates a letter tile bitmap for the given label (first letter of cleaned name).
     * Used as fallback while the real favicon loads.
     */
    @NonNull
    private static Bitmap generateLetterTile(@NonNull String label, int size, int backgroundColor, int textColor) {
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(backgroundColor);

        Paint paint = new Paint();
        paint.setAntiAlias(true);
        paint.setColor(textColor);
        paint.setTextSize(size * 0.45f);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);

        String letter = label.isEmpty() ? "?" : label.substring(0, 1).toUpperCase(Locale.ROOT);
        float x = size / 2f;
        float y = size / 2f - (paint.ascent() + paint.descent()) / 2f;
        canvas.drawText(letter, x, y, paint);
        return bitmap;
    }

    /**
     * Extracts a clean display name from a URL for the letter tile fallback.
     * Removes scheme, www., and path; returns the main domain label.
     */
    @NonNull
    private static String cleanNameForTile(@NonNull String url) {
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return "?";
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("www.")) {
                host = host.substring(4);
            }
            int dotIndex = host.indexOf('.');
            String main = dotIndex > 0 ? host.substring(0, dotIndex) : host;
            return main.isEmpty() ? "?" : main;
        } catch (Exception e) {
            return "?";
        }
    }

    @NonNull
    private static String hostOf(@NonNull String pageUrl) {
        try {
            String host = Uri.parse(pageUrl).getHost();
            if (host == null) {
                return "";
            }
            host = host.toLowerCase(Locale.ROOT);
            if (host.startsWith("www.")) {
                host = host.substring(4);
            }
            return host;
        } catch (Exception e) {
            return "";
        }
    }

    @NonNull
    private static String fileName(@NonNull String host) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            byte[] hash = digest.digest(host.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(hash.length * 2 + 4);
            for (byte b : hash) {
                String hex = Integer.toHexString(b & 0xFF);
                if (hex.length() < 2) {
                    name.append('0');
                }
                name.append(hex);
            }
            name.append(".png");
            return name.toString();
        } catch (Exception e) {
            return Integer.toHexString(host.hashCode()) + ".png";
        }
    }

    public void shutdown() {
        executor.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
        synchronized (pending) {
            pending.clear();
        }
        missing.clear();
        cache.evictAll();
        letterTiles.evictAll();
    }
}
