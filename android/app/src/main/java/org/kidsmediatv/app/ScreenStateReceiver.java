package org.kidsmediatv.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 息屏/亮屏联动: 哄睡模式保持播放, 但息屏后恢复语音控制 (顶层类规避 r8 匿名类 lambda bug). */
public class ScreenStateReceiver extends BroadcastReceiver {

    private final AppCore core;

    public ScreenStateReceiver(AppCore core) { this.core = core; }

    @Override public void onReceive(Context context, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        if (Intent.ACTION_SCREEN_OFF.equals(a)) {
            // 息屏: 哄睡模式保持播放, 恢复语音监听 (黑屏中可语音控制)
            core.onScreenOff();
        } else if (Intent.ACTION_SCREEN_ON.equals(a)) {
            core.onScreenOn();
        }
    }
}
