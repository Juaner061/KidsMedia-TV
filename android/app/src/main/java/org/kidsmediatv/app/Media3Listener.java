package org.kidsmediatv.app;

import android.os.SystemClock;

import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.common.PlaybackException;
import androidx.media3.exoplayer.analytics.AnalyticsListener;

/** Media3 分析回调：解码器/首帧/丢帧/错误 → 日志（顶层类规避 r8 内部类 bug） */
@UnstableApi
public class Media3Listener implements AnalyticsListener {

    private final AppCore host;

    public Media3Listener(AppCore host) { this.host = host; }

    @Override
    public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                                           long initializedTimestampMs, long initializationDurationMs) {
        host.onMediaEvent("[MEDIA] videoDecoder=" + decoderName + " initMs=" + initializationDurationMs
                + " (hard解码=" + (decoderName != null && !decoderName.startsWith("OMX.google") && !decoderName.startsWith("c2.android") ? "YES" : "NO?") + ")");
    }

    @Override
    public void onAudioDecoderInitialized(EventTime eventTime, String decoderName,
                                           long initializedTimestampMs, long initializationDurationMs) {
        host.onMediaEvent("[MEDIA] audioDecoder=" + decoderName);
    }

    @Override
    public void onRenderedFirstFrame(EventTime eventTime, Object output, long renderTimeMs) {
        host.onMediaEvent("[MEDIA] FIRST_FRAME rendered (wallFromPlayCmd≈"
                + (SystemClock.elapsedRealtime() - host.mediaStartWall()) + "ms)");
    }

    @Override
    public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
        host.onMediaEvent("[MEDIA] droppedFrames +" + droppedFrames + " in " + elapsedMs + "ms");
    }

    @Override
    public void onPlayerError(EventTime eventTime, PlaybackException error) {
        host.onMediaEvent("[MEDIA] ERROR " + error.getErrorCodeName() + ": "
                + (error.getCause() != null ? error.getCause().getMessage() : error.getMessage()));
    }
}
