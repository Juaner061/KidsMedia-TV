package org.kidsmediatv.app;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * PC brain server client (port 8310 via adb reverse):
 *   POST /intent        -> GLM fallback intent for UNKNOWN commands
 *   POST /story/stream  -> ndjson pipeline: {meta|audio|done|error} lines
 */
public class BrainClient {

    private final String base;   // http://127.0.0.1:8310

    public interface StoryListener {
        void onSentenceAudio(String url, int seq, int part, String text, boolean first);
        void onDone(int sentences);
        void onError(String msg);
    }

    public BrainClient(String base) { this.base = base; }

    /** GLM intent fallback. Returns {"action":..,"query":..,"reply":..} or null on failure. */
    public JSONObject parseIntent(String text, int timeoutMs) {
        try {
            JSONObject body = new JSONObject();
            body.put("text", text);
            String resp = httpPostJson(base + "/intent", body.toString(), timeoutMs);
            JSONObject j = new JSONObject(resp);
            return j.optJSONObject("intent");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Streaming story pipeline. Blocks the calling thread until done/error;
     * listener callbacks are invoked on the same thread (caller marshals to UI).
     */
    public void streamStory(String topic, String style, StoryListener lsn, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("topic", topic);
            body.put("style", style == null ? "bedtime" : style);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            c = BackendConfig.open(base + "/story/stream");
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(5000);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.getOutputStream().write(payload);
            c.getOutputStream().flush();
            int code = c.getResponseCode();
            if (code >= 400) {
                lsn.onError("HTTP" + code);
                return;
            }
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean first = true;
            int sentences = 0;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                JSONObject ev;
                try { ev = new JSONObject(line); } catch (Exception continue_) { continue; }
                String type = ev.optString("type", "");
                if ("audio".equals(type)) {
                    lsn.onSentenceAudio(base + ev.optString("url", ""),
                            ev.optInt("seq", 0), ev.optInt("part", 0),
                            ev.optString("text", ""), first);
                    first = false;
                } else if ("done".equals(type)) {
                    sentences = ev.optInt("sentences", 0);
                } else if ("error".equals(type)) {
                    lsn.onError(ev.optString("error", "unknown"));
                    return;
                }
            }
            lsn.onDone(sentences);
        } catch (Exception e) {
            lsn.onError(String.valueOf(e));
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignore) {}
        }
    }

    // ---------- HTTP ----------
    private static String httpPostJson(String urlStr, String json, int timeoutMs) throws Exception {
        HttpURLConnection c = BackendConfig.open(urlStr);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(4000);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = readAll(is);
        c.disconnect();
        if (code >= 400) throw new RuntimeException("HTTP" + code + " " + body);
        return body;
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while (is != null && (n = is.read(b)) > 0) bos.write(b, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
