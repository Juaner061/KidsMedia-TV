package org.kidsmediatv.app;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Silent picture reader shared by books and family albums. */
public class BookPlayerActivity extends Activity {
    private ImageView pageView;
    private TextView pageLabel;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private String baseUrl;
    private String[] pagePaths;
    private volatile int current;
    private volatile int generation;
    private volatile boolean closed;
    private File cacheDir;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        pageView = new ImageView(this);
        pageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(pageView, new FrameLayout.LayoutParams(-1, -1));
        pageLabel = new TextView(this);
        pageLabel.setTextColor(Color.WHITE);
        pageLabel.setTextSize(18);
        pageLabel.setBackgroundColor(0x99000000);
        pageLabel.setPadding(20, 10, 20, 10);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        lp.setMargins(24, 0, 24, 20);
        root.addView(pageLabel, lp);
        setContentView(root);
        AppCore core = AppCore.peek();
        if (core == null || !core.hasBookSession()) { finish(); return; }
        core.registerBookActivity(this);
        baseUrl = BackendConfig.mediaBase();
        pagePaths = core.bookPages();
        cacheDir = new File(getCacheDir(), "picture_pages_v2");
        cacheDir.mkdirs();
        showPage(core.bookIndex());
    }

    private void showPage(int index) {
        if (closed || pagePaths == null || index < 0 || index >= pagePaths.length) return;
        current = index;
        int request = ++generation;
        AppCore core = AppCore.peek();
        if (core != null) core.updateBookIndex(index);
        pageView.setImageDrawable(null);
        pageLabel.setText((index + 1) + " / " + pagePaths.length + "  加载中…");
        loader.execute(new LoadPage(this, index, request));
    }

    private String pageUrl(int index) {
        return baseUrl + "/media/file?p=" + Uri.encode(pagePaths[index]);
    }

    private File cacheFile(int index) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(pageUrl(index).getBytes("UTF-8"));
        StringBuilder key = new StringBuilder();
        for (byte b : digest) key.append(String.format("%02x", b & 255));
        return new File(cacheDir, key.toString() + ".image");
    }

    private File fetch(int index) throws Exception {
        File dest = cacheFile(index);
        if (dest.isFile() && dest.length() > 0) return dest;
        File temp = new File(cacheDir, dest.getName() + ".part");
        HttpURLConnection c = BackendConfig.open(pageUrl(index));
        c.setConnectTimeout(4000);
        c.setReadTimeout(15000);
        try {
            if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(temp.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new java.io.IOException("Invalid picture");
            if (!temp.renameTo(dest)) throw new java.io.IOException("Cannot commit picture cache");
            return dest;
        } finally { c.disconnect(); if (temp.exists()) temp.delete(); }
    }

    private static final class LoadPage implements Runnable {
        private final BookPlayerActivity activity;
        private final int index, request;
        LoadPage(BookPlayerActivity a, int i, int r) { activity = a; index = i; request = r; }
        @Override public void run() {
            BookPlayerActivity a = activity;
            if (a.closed || a.generation != request) return;
            try {
                File file = a.fetch(index);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
                int sample = 1;
                while (opts.outWidth / sample > 3840 || opts.outHeight / sample > 2160) sample *= 2;
                opts.inSampleSize = sample;
                opts.inJustDecodeBounds = false;
                Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
                if (bitmap == null) { file.delete(); throw new java.io.IOException("Cannot decode picture"); }
                a.ui.post(() -> {
                    if (a.closed || a.generation != request) { bitmap.recycle(); return; }
                    a.pageView.setImageBitmap(bitmap);
                    a.pageLabel.setText((index + 1) + " / " + a.pagePaths.length + "  左右切换 · 返回退出");
                    Log.i("TVLOG", "[PICTURE] page=" + (index + 1) + "/" + a.pagePaths.length
                            + " path=" + a.pagePaths[index]);
                });
                if (!a.closed && a.generation == request && index + 1 < a.pagePaths.length) {
                    try { a.fetch(index + 1); }
                    catch (Exception ignored) { /* Current page remains usable if prefetch fails. */ }
                }
            } catch (Exception e) {
                Log.i("TVLOG", "[PICTURE] load failed: " + e);
                a.ui.post(() -> {
                    if (!a.closed && a.generation == request)
                        a.pageLabel.setText((index + 1) + " / " + a.pagePaths.length + "  加载失败，按确认重试");
                });
            }
        }
    }

    private void turn(int delta) { showPage(current + delta); }
    @Override public boolean onKeyDown(int key, KeyEvent event) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_DOWN: turn(1); return true;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
                if (pageView.getDrawable() == null) showPage(current); else turn(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_UP: turn(-1); return true;
            case KeyEvent.KEYCODE_BACK:
                AppCore core = AppCore.peek();
                if (core != null) core.stopBook();
                finish(); return true;
        }
        return super.onKeyDown(key, event);
    }
    public void onVoiceCommand(String action, int arg) {
        ui.post(() -> {
            switch (action) {
                case "BOOK_NEXT": turn(1); break;
                case "BOOK_PREV": turn(-1); break;
                case "BOOK_GOTO": showPage(arg - 1); break;
                case "BOOK_EXIT":
                    AppCore core = AppCore.peek();
                    if (core != null) core.stopBook();
                    finish(); break;
            }
        });
    }
    @Override protected void onDestroy() {
        closed = true;
        ++generation;
        loader.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        pageView.setImageDrawable(null);
        AppCore core = AppCore.peek();
        if (core != null) core.onBookActivityDestroyed(this);
        super.onDestroy();
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                && AppCore.get(this).family.interceptVolumeUp(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override protected void onResume() { super.onResume(); AppCore.get(this).resumed(this); }
    @Override protected void onPause() {
        AppCore.get(this).paused(this);
        super.onPause();
    }
}
