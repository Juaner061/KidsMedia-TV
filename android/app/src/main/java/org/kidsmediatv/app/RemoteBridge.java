package org.kidsmediatv.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * P0-13 手机遥控桥: TV ↔ PC 走 HTTP 长轮询 (等价 WebSocket, P1 允许; 零新依赖).
 *  - 每 25s 长轮询 /api/tv/poll 取手机命令 → 汇入 AppCore 统一管线 (禁止第二套播放实现)
 *  - 每 1.5s POST /api/tv/state 回传播放器快照 (SOURCE OF TRUTH = TV PLAYER)
 *  - 配对码: TV 生成 → POST /api/tv/paircode → overlay 展示 (90s 周期, 供手机配对)
 *  - 断线退避 1/2/5/10/30s (复用 BackendConnectionManager 思路)
 */
public final class RemoteBridge {

    private static final String TAG = AppCore.TVLOG;
    private static final String DEVICE = "living_room_tv";
    private static final long[] BACKOFF = {1000, 2000, 5000, 10000, 30000};

    private static volatile boolean running = false;

    public static synchronized void start(Context ctx) {
        if (running) return;
        running = true;
        final Context app = ctx.getApplicationContext();
        Thread p = new Thread(() -> pollLoop(app), "remote-poll");
        Thread s = new Thread(() -> stateLoop(app), "remote-state");
        p.start();
        s.start();
        Log.i(TAG, "[REMOTE] bridge started");
    }

    public static synchronized void stop() { running = false; }

    // ---------------- 命令长轮询 ----------------

    private static void pollLoop(Context app) {
        long backoff = BACKOFF[0];
        while (running) {
            try {
                String r = httpGet(BackendConfig.mediaBase()
                        + "/api/tv/poll?device_id=" + DEVICE + "&timeout=25", 30000);
                backoff = BACKOFF[0];
                JSONObject j = new JSONObject(r);   // P1: 配对码改为用户主动进入"手机遥控"时生成, 不再周期弹 overlay
                JSONArray cmds = j.optJSONArray("commands");
                if (cmds != null) {
                    for (int i = 0; i < cmds.length(); i++) {
                        try {
                            execute(app, cmds.optJSONObject(i));
                        } catch (Throwable t) {
                            Log.i(TAG, "[REMOTE_COMMAND_REJECT] " + t);
                        }
                    }
                }
            } catch (Throwable t) {   // Throwable: 任何错误都不能杀死轮询线程
                sleep(backoff);
                backoff = Math.min(backoff * 2, BACKOFF[BACKOFF.length - 1]);
                Log.i(TAG, "[TV_WS_DISCONNECTED] poll fail: " + t + " retry " + backoff + "ms");
            }
        }
    }


    // ---------------- 命令执行 (汇入 AppCore, 禁止第二套播放) ----------------

    private static void execute(Context app, JSONObject cmd) throws Exception {
        if (cmd == null) return;
        String rid = cmd.optString("request_id", "");
        String client = cmd.optString("client_id", "");
        String key = client + ":" + rid;
        SharedPreferences history = app.getSharedPreferences("remote_command_results_v1", Context.MODE_PRIVATE);
        String result = history.getString(key, null);
        if (result == null) {
            if (rid.length() == 0 || cmd.optLong("expires_at_ms", 0) <= System.currentTimeMillis()) {
                result = "expired";
            } else {
                // Persist before dispatch: after a process crash never repeat an uncertain NEXT/PLAY.
                if (history.getAll().size() >= 256) {
                    SharedPreferences.Editor cleanup = history.edit();
                    for (String old : history.getAll().keySet()) {
                        if (old.startsWith("ts:")) continue;
                        if (System.currentTimeMillis() - history.getLong("ts:" + old, 0) > 120000) {
                            cleanup.remove(old).remove("ts:" + old);
                        }
                    }
                    cleanup.commit();
                }
                if (!history.edit().putString(key, "uncertain").putLong("ts:" + key, System.currentTimeMillis()).commit()) {
                    throw new IllegalStateException("Cannot persist command receipt");
                }
                try { result = dispatch(app, cmd) ? "executed" : "failed"; }
                catch (Throwable t) { result = "uncertain"; Log.e(TAG, "command dispatch failed", t); }
                if (!history.edit().putString(key, result).commit()) result = "uncertain";
            }
        }
        JSONObject ack = new JSONObject();
        ack.put("client_id", client); ack.put("request_id", rid); ack.put("status", result);
        httpPost(BackendConfig.mediaBase() + "/api/tv/ack", ack.toString());
    }

    private static boolean dispatch(Context app, JSONObject cmd) {
        String type = cmd.optString("type", "");
        String reqId = cmd.optString("request_id", "");
        String folder = cmd.optString("folder", "");
        AppCore core = AppCore.get(app);
        boolean ok;
        switch (type) {
            case "NAV": ok = core.navigate(cmd.optString("key")); break;
            case "LIBRARY_HOME": ok = core.libraryHome(); break;
            case "SLEEP_TIMER": ok = core.setSleepTimer(cmd.optInt("minutes", -1)); break;
            case "VOLUME_LIMIT": ok = core.family.setLimit(cmd.optInt("percent", -1)); break;
            case "PLAY": {
                String sm = cmd.optString("start_mode");
                if ("RANDOM".equals(sm)) { ok = core.playFolder(folder, false, -1); break; }
                boolean fromStart = "FROM_START".equals(sm);
                int ep = cmd.optInt("episode", 0);
                ok = core.playFolder(folder, fromStart, "SPECIFIC_EPISODE".equals(sm) ? ep : 0);
                break;
            }
            case "PAUSE": ok = core.remotePause(); break;
            case "RESUME": ok = core.remoteResume(); break;
            case "STOP": ok = core.remoteStop(); break;
            case "NEXT": ok = core.remoteNext(); break;
            case "PREVIOUS": ok = core.remotePrevious(); break;
            case "SEEK": ok = core.remoteSeek(cmd.optLong("position_ms", 0)); break;
            case "SET_MUTE": ok = core.remoteSetMute(cmd.optBoolean("muted", true)); break;
            case "SHOW_VIDEO": ok = core.showVideoSurface(); break;
            case "SET_VOLUME": ok = core.remoteSetVolume((float) cmd.optDouble("volume", 1.0)); break;
            case "SET_VOLUME_STEP": ok = core.remoteSetVolumeStep(cmd.optInt("step", -1)); break;
            case "SET_PLAY_MODE": ok = core.setPlayMode(cmd.optString("mode", "SEQ")); break;   // P19
            default: ok = false;
        }
        AssistantLogger al = AssistantLogger.peek();
        if (al != null) al.event(null, ok ? "REMOTE_COMMAND_ACK" : "REMOTE_COMMAND_REJECT",
                "request_id=" + reqId + " type=" + type + " result=" + (ok ? "OK" : "FAIL"));
        Log.i(TAG, "[REMOTE_COMMAND] type=" + type + " -> " + (ok ? "ACK OK" : "REJECT/FAIL"));
        return ok;
    }

    // ---------------- 状态回传 ----------------

    private static void stateLoop(Context app) {
        final AppCore core = AppCore.get(app);
        while (running) {
            try {
                JSONObject snap = core.playbackSnapshot();
                snap.put("device_id", DEVICE);
                httpPost(BackendConfig.mediaBase() + "/api/tv/state", snap.toString());
                boolean playing = "PLAYING".equals(snap.optString("state"));
                Thread.sleep(playing ? 1500 : 3000);
            } catch (Throwable t) {   // 状态回传线程同样不允许死亡
                sleep(3000);
            }
        }
    }

    // ---------------- 工具 ----------------

    private static void sleep(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (running && System.currentTimeMillis() < end) {
            try { Thread.sleep(200); } catch (InterruptedException e) { return; }
        }
    }

    static String httpGet(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = BackendConfig.open(url);
        c.setConnectTimeout(4000);
        c.setReadTimeout(timeoutMs);
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        in.close();
        c.disconnect();
        return bos.toString("UTF-8");
    }

    static void httpPost(String url, String json) throws Exception {
        HttpURLConnection c = BackendConfig.open(url);
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(4000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (java.io.OutputStream out = c.getOutputStream()) {
                out.write(json.getBytes(StandardCharsets.UTF_8));
            }
            int status = c.getResponseCode();
            if (status < 200 || status >= 300) throw new java.io.IOException("HTTP " + status);
            try (InputStream in = c.getInputStream()) { while (in.read() != -1) { } }
        } finally { c.disconnect(); }
    }
}
