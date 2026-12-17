package org.kidsmediatv.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 助手独立滚动日志 (不再依赖 logcat —— MTK audit 会刷掉关键历史).
 *
 * 位置: files/logs/assistant-current.log (即 /sdcard/Android/data/org.kidsmediatv.app/files/logs/)
 * 滚动: 2MB/份, 最多 5 份备份 (assistant-1.log .. assistant-5.log), 超出丢弃最旧.
 * 写入: 单线程异步, 不阻塞音频线程; 默认不落原始 PCM.
 * 事件: AUDIO_START/AUDIO_END/RMS/VAD_START/VAD_END/BACKEND_STATUS/ASR_REQUEST/
 *       ASR_RESPONSE/WAKE_MATCH/INTENT/MEDIA_RESOLVE/PLAYER_START/PLAYER_STOP/ERROR
 * 每次 speech session 带 trace=<6位hex>, 串起 一次唤醒→指令→播放 全链路.
 */
public final class AssistantLogger {

    private static final String TAG = AppCore.TAG;
    private static final long MAX_BYTES = 2L * 1024 * 1024;
    private static final int MAX_BACKUPS = 5;

    private static volatile AssistantLogger sInstance;
    private static volatile String lastTrace = null;

    public static AssistantLogger get(Context ctx) {
        if (sInstance == null) {
            synchronized (AssistantLogger.class) {
                if (sInstance == null) sInstance = new AssistantLogger(ctx.getApplicationContext());
            }
        }
        return sInstance;
    }

    /** 未初始化时返回 null (早期调用方自行降级为仅 logcat) */
    public static AssistantLogger peek() { return sInstance; }

    /** 最近一次带 trace 的事件的 trace (跨类串联: INTENT 后的 PLAYER_START 等) */
    public static String lastTrace() { return lastTrace; }

    private final File dir;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private AssistantLogger(Context app) {
        dir = new File(app.getFilesDir(), "logs");
        if (!dir.exists()) dir.mkdirs();
    }

    /** 结构化事件: trace 可为 null; kv 形如 "k=v k2=v2" */
    public void event(String trace, String event, String kv) {
        if (trace != null) lastTrace = trace;
        if (!"RMS".equals(event)) write((trace == null ? "" : "trace=" + trace + " ") + event);
    }

    private void write(final String s) {
        io.execute(() -> {
            try {
                File cur = new File(dir, "assistant-current.log");
                if (cur.length() >= MAX_BYTES) rotate();
                FileWriter w = new FileWriter(cur, true);
                w.write(ts.format(new Date()) + " " + s + "\n");
                w.close();
            } catch (IOException e) {
                Log.w(TAG, "[APPLOG] write failed: " + e);
            }
        });
    }

    private void rotate() {
        new File(dir, "assistant-" + MAX_BACKUPS + ".log").delete();
        for (int i = MAX_BACKUPS - 1; i >= 1; i--) {
            File f = new File(dir, "assistant-" + i + ".log");
            if (f.exists()) f.renameTo(new File(dir, "assistant-" + (i + 1) + ".log"));
        }
        new File(dir, "assistant-current.log").renameTo(new File(dir, "assistant-1.log"));
    }
}
