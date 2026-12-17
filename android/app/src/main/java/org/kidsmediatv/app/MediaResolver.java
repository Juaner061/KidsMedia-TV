package org.kidsmediatv.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;

/**
 * 媒体解析器: 查询 PC Media Server(/media/search) + 断点续播(/media/progress)
 * Android 内置 org.json 解析。
 */
public class MediaResolver {

    private final String base;       // http://127.0.0.1:8090

    public MediaResolver(String base) { this.base = base; }

    /** 返回第一个命中(series/file); 跳过 book — 绘本走 searchBook(); null=未找到 */
    public MediaCollection search(String query) throws Exception {
        String url = base + "/media/search?q=" + URLEncoder.encode(query, "UTF-8");
        JSONObject j = new JSONObject(httpGet(url));
        JSONArray hits = j.optJSONArray("hits");
        if (hits == null || hits.length() == 0) return null;
        JSONObject h = null;
        for (int i = 0; i < hits.length(); i++) {
            JSONObject cand = hits.getJSONObject(i);
            if ("book".equals(cand.optString("type"))) continue;   // 绘本不是系列
            h = cand;
            break;
        }
        if (h == null) return null;
        JSONArray items = h.getJSONArray("items");
        MediaCollection c = new MediaCollection();
        c.title = h.getString("title");
        c.type = h.getString("type");
        c.seasonCount = h.optInt("seasons_count", 1);   // P0-14
        c.indexes = new int[items.length()];
        c.titles = new String[items.length()];
        c.paths = new String[items.length()];
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            c.indexes[i] = it.getInt("index");
            c.titles[i] = it.getString("title");
            c.paths[i] = it.getString("path");
        }
        return c;
    }

    /** 可播 URL(中文路径已编码) */
    public String playableUrl(String relPath) throws Exception {
        return base + "/media/file?p=" + URLEncoder.encode(relPath, "UTF-8");
    }

    /** 绘本命中: {title, pages[]} */
    public static final class BookHit {
        public final String title;
        public final String[] pages;
        BookHit(String title, String[] pages) { this.title = title; this.pages = pages; }
    }

    /** 在 search 命中为空后调用: 只认 type=book 的 hit */
    public BookHit searchBook(String query) throws Exception {
        String url = base + "/media/search?q=" + URLEncoder.encode(query, "UTF-8");
        JSONObject j = new JSONObject(httpGet(url));
        JSONArray hits = j.optJSONArray("hits");
        if (hits == null) return null;
        for (int h = 0; h < hits.length(); h++) {
            JSONObject hit = hits.getJSONObject(h);
            if (!"book".equals(hit.optString("type"))) continue;
            JSONArray items = hit.getJSONArray("items");
            String[] pages = new String[items.length()];
            for (int i = 0; i < items.length(); i++) {
                pages[i] = items.getJSONObject(i).getString("path");
            }
            return new BookHit(hit.getString("title"), pages);
        }
        return null;
    }

    /** 读取断点: 返回 {episode_index, position_ms}; 无记录返回 null */
    public JSONObject loadProgress(String title) {
        try {
            String url = base + "/media/progress?title=" + URLEncoder.encode(title, "UTF-8");
            JSONObject j = new JSONObject(httpGet(url));
            AssistantLogger al = AssistantLogger.peek();
            if (al != null) al.event(null, "PROGRESS_LOAD", title + " -> " + j);
            return j.has("episode_index") ? j : null;
        } catch (Exception e) {
            AssistantLogger al = AssistantLogger.peek();
            if (al != null) al.event(null, "PROGRESS_LOAD_FAIL", AssistantEngine.shortErr(e));
            return null;
        }
    }

    /** 清除系列断点 (播完全季/文件变更后调用) */
    public void clearProgress(String title) {
        try {
            JSONObject j = new JSONObject();
            j.put("title", title);
            j.put("clear", true);
            httpPostJson(base + "/media/progress", j.toString());
        } catch (Exception ignore) {}
    }

    public void saveProgress(String title, String file, int episodeIndex, long positionMs, long durationMs) {
        try {
            JSONObject j = new JSONObject();
            j.put("title", title);
            j.put("file", file);
            j.put("episode_index", episodeIndex);
            j.put("position_ms", positionMs);
            if (durationMs > 0) j.put("duration_ms", durationMs);
            httpPostJson(base + "/media/progress", j.toString());
            AssistantLogger al = AssistantLogger.peek();
            if (al != null) al.event(null, "PROGRESS_POST", "ok " + title + " ep" + episodeIndex + " @" + positionMs);
        } catch (Exception e) {
            AssistantLogger al = AssistantLogger.peek();
            if (al != null) al.event(null, "PROGRESS_POST_FAIL", AssistantEngine.shortErr(e));
        }
    }

    // ---------- HTTP ----------
    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection c = BackendConfig.open(urlStr);
        c.setConnectTimeout(3000);
        c.setReadTimeout(8000);
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = readAll(is);
        c.disconnect();
        if (code >= 400) throw new RuntimeException("HTTP" + code + " " + body);
        return body;
    }

    private static String httpPostJson(String urlStr, String json) throws Exception {
        HttpURLConnection c = BackendConfig.open(urlStr);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(3000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.getOutputStream().write(json.getBytes("UTF-8"));
        int code = c.getResponseCode();
        String body = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        return body;
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while (is != null && (n = is.read(b)) > 0) bos.write(b, 0, n);
        return bos.toString("UTF-8");
    }
}
