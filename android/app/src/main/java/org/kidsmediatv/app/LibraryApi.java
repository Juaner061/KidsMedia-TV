package org.kidsmediatv.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;

/** P0-12 媒体库数据层: /api/library + detail + 封面 (内存 LruCache) + catalog 本地缓存 */
public final class LibraryApi {

    public static class Family {
        public String id, title, category, mediaType;
        public JSONArray seasons;          // [{media_id, folder, display_title, season, edition, ...}]
        public JSONObject progress;        // 最新观看进度 (可 null)
    }

    public static class Library {
        public JSONArray families;
        public JSONArray continueWatching;
        public String raw;
    }

    public static String httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = BackendConfig.open(url);
        c.setConnectTimeout(4000);
        c.setReadTimeout(timeoutMs);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while (is != null && (n = is.read(buf)) > 0) bos.write(buf, 0, n);
        if (is != null) is.close();
        c.disconnect();
        String s = bos.toString("UTF-8");
        if (code >= 400) throw new RuntimeException("HTTP" + code);
        return s;
    }

    /** GET /api/library; 失败抛异常 (调用方决定离线/缓存回退) */
    public static Library fetchLibrary() throws Exception {
        String raw = httpGet(BackendConfig.mediaBase() + "/api/library", 12000);
        JSONObject j = new JSONObject(raw);
        Library lib = new Library();
        lib.families = j.optJSONArray("families");
        lib.continueWatching = j.optJSONArray("continue_watching");
        lib.raw = raw;
        return lib;
    }

    public static JSONObject fetchDetail(String familyId) throws Exception {
        return new JSONObject(httpGet(BackendConfig.mediaBase()
                + "/api/library/detail?id=" + java.net.URLEncoder.encode(familyId, "UTF-8"), 12000));
    }

    // ---------------- catalog 本地缓存 (P13) ----------------

    public static void saveCache(Context ctx, String raw) {
        try {
            FileOutputStream f = new FileOutputStream(new File(ctx.getFilesDir(), "last_library_catalog.json"));
            f.write(raw.getBytes("UTF-8"));
            f.close();
        } catch (Exception ignore) {}
    }

    public static String loadCache(Context ctx) {
        try {
            return new String(java.nio.file.Files.readAllBytes(
                    new File(ctx.getFilesDir(), "last_library_catalog.json").toPath()), "UTF-8");
        } catch (Throwable t) {
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(
                        new File(ctx.getFilesDir(), "last_library_catalog.json"));
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) bos.write(b, 0, n);
                in.close();
                return bos.toString("UTF-8");
            } catch (Exception ignore) {
                return null;
            }
        }
    }

    public static Library parse(String raw) throws Exception {
        JSONObject j = new JSONObject(raw);
        Library lib = new Library();
        lib.families = j.optJSONArray("families");
        lib.continueWatching = j.optJSONArray("continue_watching");
        lib.raw = raw;
        return lib;
    }

    // ---------------- 封面 (P5): LruCache + 异步解码 ----------------

    private static final BitmapLruCache COVER_CACHE = new BitmapLruCache(48);

    static void clearCache(Context context) {
        COVER_CACHE.clear();
        new File(context.getFilesDir(), "last_library_catalog.json").delete();
    }

    public static Bitmap coverFromMemory(String id) {
        return COVER_CACHE.get(id);
    }

    public static void putCover(String id, Bitmap bmp) {
        COVER_CACHE.put(id, bmp);
    }

    /** 同步下载 + 降采样 (调用方自管线程); 失败返回 null (UI 用分类占位图) */
    public static Bitmap fetchCover(String id, int reqW) {
        try {
            HttpURLConnection c = BackendConfig.open(
                    BackendConfig.mediaBase() + "/api/cover/" + java.net.URLEncoder.encode(id, "UTF-8"));
            c.setConnectTimeout(4000);
            c.setReadTimeout(15000);
            int code = c.getResponseCode();
            if (code != 200) {
                c.disconnect();
                return null;
            }
            InputStream in = c.getInputStream();
            byte[] raw = readAll(in, 3 * 1024 * 1024);
            in.close();
            c.disconnect();
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            int sample = 1;
            while (o.outWidth / (sample * 2) >= reqW) sample *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, o);
            if (bmp != null) COVER_CACHE.put(id, bmp);
            return bmp;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in, int cap) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0 && bos.size() < cap) bos.write(b, 0, n);
        return bos.toByteArray();
    }
}
