package org.kidsmediatv.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 前台服务: 保活助手引擎. 与界面解耦 — 退出/按Home/熄屏均不影响.
 * 命令通道(调试): am startservice / am start-foreground.
 */
public class AssistantService extends Service {

    private static final String CHANNEL_ID = "assistant";
    private static final int NOTIF_ID = 42;

    public static void start(Context ctx) {
        Intent it = new Intent(ctx, AssistantService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(it);
        else ctx.startService(it);
    }

    public static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, AssistantService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        promoteForeground();
        RemoteBridge.start(this);   // P0-13: 手机遥控长轮询 + 状态回传
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        promoteForeground();
        AppCore.get(this).ensureAssistant();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        Log.i(AppCore.TAG, "[SVC] AssistantService destroyed");
        AppCore core = AppCore.peek();
        if (core != null) core.stopAssistant();
        RemoteBridge.stop();
        stopForeground(true);
        super.onDestroy();
    }

    private void promoteForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "小酷助手",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        BackendConfig.load(this);
        boolean voice = BackendConfig.voiceAllowed(this);
        b.setSmallIcon(R.drawable.notification_icon)
                .setContentTitle("KidsMedia TV")
                .setContentText(voice ? "麦克风已启用，可说“小酷小酷”唤醒" : "媒体播放与手机遥控")
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 30) {
            int type = Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0;
            if (voice) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(NOTIF_ID, b.build(), type);
        } else {
            startForeground(NOTIF_ID, b.build());
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
