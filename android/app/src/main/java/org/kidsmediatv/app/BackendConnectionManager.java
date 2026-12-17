package org.kidsmediatv.app;

import android.content.Context;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * PC backend 连接管理.
 *
 * 周期探测三件套 /health: asr(8300) / media(8090) / router=brain(8310).
 * 状态: UNKNOWN(启动初始) → ONLINE(全部可达) / OFFLINE(全挂) / RECOVERING(掉过后在重试).
 * 失败退避: 1s → 2s → 5s → 10s → 30s ( ONLINE 后回到 10s 周期探测 ).
 * 一次 Connection refused 绝不停掉 Assistant —— 业务请求失败时 noteFailure() 立即转入恢复探测.
 */
public final class BackendConnectionManager {

    public static final String ST_UNKNOWN = "UNKNOWN";
    public static final String ST_ONLINE = "ONLINE";
    public static final String ST_OFFLINE = "OFFLINE";
    public static final String ST_RECOVERING = "RECOVERING";

    private static final long[] BACKOFF_MS = {1000, 2000, 5000, 10000, 30000};
    private static final long ONLINE_POLL_MS = 10000;
    private static final int PROBE_TIMEOUT_MS = 2500;

    public interface Listener {
        /** 探测线程回调, 订阅方自行切线程 */
        void onBackendStatus(String state, boolean asr, boolean media, boolean router);
    }

    private static volatile BackendConnectionManager sInstance;

    public static BackendConnectionManager get(Context ctx) {
        if (sInstance == null) {
            synchronized (BackendConnectionManager.class) {
                if (sInstance == null) sInstance = new BackendConnectionManager();
            }
        }
        return sInstance;
    }

    /** 热路径查询用 (音频线程), 未初始化返回 null */
    public static BackendConnectionManager peek() { return sInstance; }

    private volatile String state = ST_UNKNOWN;
    private volatile boolean asrUp = false, mediaUp = false, routerUp = false;
    private volatile boolean running = false;
    private volatile long nextProbeAt = 0;     // elapsedRealtime; poke 可提前
    private volatile Listener listener;
    private Thread thread;

    private BackendConnectionManager() {}

    public void setListener(Listener l) { listener = l; }

    public synchronized void start() {
        if (running) return;
        running = true;
        nextProbeAt = 0;
        thread = new Thread(this::loop, "backend-probe");
        thread.start();
    }

    public synchronized void stop() { running = false; }

    public String state() { return state; }
    public boolean asrUp() { return asrUp; }
    public boolean mediaUp() { return mediaUp; }
    public boolean routerUp() { return routerUp; }
    public boolean allUp() { return asrUp && mediaUp && routerUp; }

    /** 业务请求失败时调用: 立即进入恢复探测, 不等周期 */
    public void noteFailure() {
        if (ST_ONLINE.equals(state)) {
            state = ST_RECOVERING;
            notifyListener();
        }
        nextProbeAt = SystemClock.elapsedRealtime();
    }

    // ================= 探测循环 =================

    private void loop() {
        int failStreak = 0;
        while (running) {
            boolean a = probe(BackendConfig.asrBase());
            boolean m = probe(BackendConfig.mediaBase());
            boolean r = probe(BackendConfig.brainBase());
            asrUp = a; mediaUp = m; routerUp = r;

            boolean all = a && m && r;
            boolean none = !a && !m && !r;
            String prev = state, next;
            if (all) next = ST_ONLINE;
            else if (ST_ONLINE.equals(prev)) next = ST_RECOVERING;
            else if (none) next = ST_OFFLINE;
            else if (ST_UNKNOWN.equals(prev)) next = ST_UNKNOWN;   // 首轮部分可达: 再看一轮
            else next = ST_RECOVERING;
            state = next;

            long sleep;
            if (ST_ONLINE.equals(next)) {
                failStreak = 0;
                sleep = ONLINE_POLL_MS;
            } else {
                if (!ST_UNKNOWN.equals(next) || !ST_UNKNOWN.equals(prev)) failStreak++;
                sleep = BACKOFF_MS[Math.min(failStreak, BACKOFF_MS.length - 1)];
            }
            if (!next.equals(prev)) notifyListener();

            long deadline = SystemClock.elapsedRealtime() + sleep;
            while (running && SystemClock.elapsedRealtime() < deadline
                    && SystemClock.elapsedRealtime() >= nextProbeAt) {
                try { Thread.sleep(150); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void notifyListener() {
        Listener l = listener;
        if (l != null) l.onBackendStatus(state, asrUp, mediaUp, routerUp);
    }

    /** 服务有 HTTP 响应即算在线 (不看业务码) */
    private static boolean probe(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/health").openConnection();
            c.setConnectTimeout(PROBE_TIMEOUT_MS);
            c.setReadTimeout(PROBE_TIMEOUT_MS);
            return c.getResponseCode() < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignore) {}
        }
    }
}
