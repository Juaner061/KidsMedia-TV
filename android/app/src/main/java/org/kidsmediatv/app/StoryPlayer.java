package org.kidsmediatv.app;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Queued playback of streamed story segments (wav files from brain server).
 * - enqueue(url): appends when player is playing; plays immediately when idle
 * - onEnded: pops next segment (with small gap for natural sentence pauses)
 * - stop(): abort pipeline playback
 */
public class StoryPlayer implements Player.Listener {

    private static final String TAG = "TVLOG";

    public interface Listener {
        void onStoryStart();
        void onStoryDone(int playedSegments);
        void onStoryFail(String msg);
    }

    private final ExoPlayer player;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final Deque<String[]> queue = new ArrayDeque<>();   // {url, text}
    private boolean active = false;
    private int played = 0;
    private boolean awaitingFirst = true;

    public StoryPlayer(ExoPlayer player, Listener listener) {
        this.player = player;
        this.listener = listener;
        player.addListener(this);
    }

    public boolean isActive() { return active; }

    /** Call on UI thread. */
    public void enqueue(String url, String text) {
        if (!active) {
            active = true;
            played = 0;
            awaitingFirst = true;
            listener.onStoryStart();
            notifyEngine(true);
            playNow(url);
            return;
        }
        // if current item still buffering/playing, queue; if idle/ended, play now
        if (player.getPlaybackState() == Player.STATE_BUFFERING
                || player.getPlaybackState() == Player.STATE_READY) {
            queue.add(new String[]{url, text});
        } else {
            playNow(url);
        }
    }

    /** Echo suppression: engine must ignore mic while we speak. */
    private void notifyEngine(boolean playing) {
        if (engineRef != null) engineRef.notifyTtsPlayback(playing);
    }

    private AssistantEngine engineRef;

    public void attachEngine(AssistantEngine engine) { this.engineRef = engine; }

    private void playNow(String url) {
        Log.i(TAG, "[STORY-PLAY] segment started");
        player.setMediaItem(MediaItem.fromUri(url));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    /** Called by StoryGapRun after the inter-sentence pause. */
    void playNext(String url) {
        playNow(url);
    }

    /** Abort story playback (e.g. user said stop). Call on UI thread. */
    public void stop() {
        if (!active) return;
        active = false;
        queue.clear();
        notifyEngine(false);
        ui.post(() -> {
            player.stop();
            player.clearMediaItems();
        });
    }

    // ---------------- Player.Listener (UI thread) ----------------

    @Override
    public void onPlaybackStateChanged(int state) {
        if (!active) return;
        if (state == Player.STATE_ENDED) {
            played++;
            String[] next = queue.poll();
            if (next != null) {
                // small gap between sentences (natural pause)
                ui.postDelayed(new StoryGapRun(this, next[0]), 350);
            } else {
                boolean wasActive = active;
                active = false;
                notifyEngine(false);
                if (wasActive) listener.onStoryDone(played);
            }
        } else if (state == Player.STATE_READY && awaitingFirst) {
            awaitingFirst = false;
        }
    }

    @Override
    public void onPlayerError(androidx.media3.common.PlaybackException e) {
        Log.i(TAG, "[STORY-PLAY] error: " + e);
        if (active) {
            // skip bad segment, try next
            String[] next = queue.poll();
            if (next != null) playNow(next[0]);
            else {
                active = false;
                listener.onStoryFail(String.valueOf(e));
            }
        }
    }
}
