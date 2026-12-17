package org.kidsmediatv.app;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;

/** Credentials are scoped to the configured origin and service port. */
final class BackendConfig {
    static final String TRANSPORT_LAN = "LAN";
    static final String TRANSPORT_ADB_REVERSE = "ADB_REVERSE";
    private static final String PREFS = "backend";
    private static volatile Settings current = new Settings(false, "127.0.0.1", 8300, 8310, 8090,
            "", "", "", false);

    static final class Settings {
        final boolean adb;
        final String host;
        final int asrPort, brainPort, mediaPort;
        final String asrToken, brainToken, mediaToken;
        final boolean voice;

        Settings(boolean adb, String host, int asrPort, int brainPort, int mediaPort,
                 String asrToken, String brainToken, String mediaToken, boolean voice) {
            this.adb = adb;
            this.host = host;
            this.asrPort = asrPort;
            this.brainPort = brainPort;
            this.mediaPort = mediaPort;
            this.asrToken = asrToken;
            this.brainToken = brainToken;
            this.mediaToken = mediaToken;
            this.voice = voice;
        }

        String targetHost() { return adb ? "127.0.0.1" : host; }
        String base(int port) { return "http://" + targetHost() + ":" + port; }

        String authorization(Uri uri) {
            if (!"http".equals(uri.getScheme()) || !targetHost().equalsIgnoreCase(uri.getHost())) return null;
            int port = uri.getPort();
            String token = port == asrPort ? asrToken : port == brainPort ? brainToken
                    : port == mediaPort ? mediaToken : "";
            return token.isEmpty() ? null : "Bearer " + token;
        }
    }

    private BackendConfig() {}

    static void load(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        current = new Settings(p.getBoolean("adb", false), p.getString("host", "127.0.0.1"),
                p.getInt("asr_port", 8300), p.getInt("brain_port", 8310), p.getInt("media_port", 8090),
                p.getString("asr_token", ""), p.getString("brain_token", ""),
                p.getString("media_token", ""), p.getBoolean("voice", false));
    }

    static void save(Context context, Settings settings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("adb", settings.adb).putString("host", settings.host)
                .putInt("asr_port", settings.asrPort).putInt("brain_port", settings.brainPort)
                .putInt("media_port", settings.mediaPort).putString("asr_token", settings.asrToken)
                .putString("brain_token", settings.brainToken).putString("media_token", settings.mediaToken)
                .putBoolean("voice", settings.voice).apply();
        current = settings;
    }

    static Settings settings() { return current; }
    static String transport() { return current.adb ? TRANSPORT_ADB_REVERSE : TRANSPORT_LAN; }
    static String pcHost() { return current.host; }
    static boolean isLan() { return !current.adb; }
    static String mediaBase() { Settings s = current; return s.base(s.mediaPort); }
    static String asrBase() { Settings s = current; return s.base(s.asrPort); }
    static String asrUrl() { return asrBase() + "/asr"; }
    static String brainBase() { Settings s = current; return s.base(s.brainPort); }

    static boolean voiceAllowed(Context context) {
        return current.voice && !current.asrToken.isEmpty() &&
                (Build.VERSION.SDK_INT < 23 ||
                 context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED);
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        String header = current.authorization(Uri.parse(url));
        if (header != null) connection.setRequestProperty("Authorization", header);
        return connection;
    }

    static ExoPlayer newPlayer(Context context) {
        // A data-spec header also covers ranged reads and is selected for each URL.
        ResolvingDataSource.Factory source = new ResolvingDataSource.Factory(
                new DefaultDataSource.Factory(context), spec -> {
                    String header = current.authorization(spec.uri);
                    return header == null ? spec : spec.withAdditionalHeaders(
                            Collections.singletonMap("Authorization", header));
                });
        return new ExoPlayer.Builder(context)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(source))
                .build();
    }
}
