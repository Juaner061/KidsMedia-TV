package org.kidsmediatv.app;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.security.SecureRandom;

/** P0-13.1 手机遥控配对页: 电视生成一次性配对码 + QR (微信扫码即自动配对).
 *  QR 由 PC 离线生成 (/api/remote/qr.png, 内容仅含 pair URL + 一次性 code, 无任何 token).
 *  BACK/过期/配对成功 → code 立即失效; 已配对设备数量轮询显示; [清除所有手机授权] 二次确认. */
public class MobileRemotePairActivity extends Activity {

    private static final String TAG = AppCore.TVLOG;
    private static final int CODE_TTL_S = 300;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout box;
    private FrameLayout qrFrame;
    private TextView qrText, codeText, expireText, statusText, countText, revokeBtn;
    private String code = "";
    private int baselineCount = -1;
    private boolean revoked = false;
    private boolean revokeArmed = false;
    private final Runnable expireRun = new ExpireRun(this);
    private final Runnable countPoll = new PairedCountPoll(this);
    private int remainS = CODE_TTL_S;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        generateAndRegister();
        ui.post(countPoll);
    }

    private int dp(float v) {
        float d = getResources().getDisplayMetrics().density;
        return (int) (v * (d >= 1.5f && d < 2f ? 1.5f : 2f));
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(40), dp(36), dp(40), dp(30));
        root.setBackgroundColor(0xFF0B0E14);
        setContentView(root);
        box = root;

        TextView title = new TextView(this);
        title.setText("手机遥控");
        title.setTextColor(Color.WHITE);
        title.setTextSize(34);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title, lpWrap());

        root.addView(subLine("微信扫一扫，即可用手机控制电视"));

        qrFrame = new FrameLayout(this);
        GradientDrawable qrBg = new GradientDrawable();
        qrBg.setColor(Color.WHITE);
        qrBg.setCornerRadius(dp(10));
        qrFrame.setBackground(qrBg);

        qrText = new TextView(this);
        qrText.setText("生成中…");
        qrText.setTextColor(0xFF9AA5B5);
        qrText.setTextSize(24);
        qrText.setGravity(Gravity.CENTER);
        qrFrame.addView(qrText, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(dp(250), dp(250));
        qlp.topMargin = dp(24);
        root.addView(qrFrame, qlp);

        codeText = new TextView(this);
        codeText.setTextColor(0xFFFFE08A);
        codeText.setTextSize(40);
        codeText.setTypeface(null, Typeface.BOLD);
        codeText.setGravity(Gravity.CENTER);
        root.addView(codeText, lpWrap());

        root.addView(subLine("配对码 5 分钟内有效 · 成功一次即失效"));
        expireText = new TextView(this);
        expireText.setTextColor(0xFF9AA5B5);
        expireText.setTextSize(18);
        expireText.setGravity(Gravity.CENTER);
        root.addView(expireText, lpWrap());

        statusText = new TextView(this);
        statusText.setTextColor(0xFF9AA5B5);
        statusText.setTextSize(20);
        statusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = lpWrap();
        slp.topMargin = dp(18);
        root.addView(statusText, slp);

        countText = new TextView(this);
        countText.setTextColor(0xFF9AA5B5);
        countText.setTextSize(18);
        countText.setGravity(Gravity.CENTER);
        root.addView(countText, lpWrap());

        revokeBtn = new TextView(this);
        revokeBtn.setText("清除所有手机授权");
        revokeBtn.setTextColor(0xFFFF8A8A);
        revokeBtn.setTextSize(16);
        revokeBtn.setPadding(dp(20), dp(14), dp(20), dp(14));
        revokeBtn.setGravity(Gravity.CENTER);
        revokeBtn.setVisibility(View.GONE);
        revokeBtn.setOnClickListener(v -> {
            if (!revokeArmed) {
                revokeArmed = true;
                revokeBtn.setText("再点一次确认清除");
                return;
            }
            revokeArmed = false;
            revokeBtn.setVisibility(View.GONE);
            new Thread(() -> {
                try {
                    RemoteBridge.httpPost(BackendConfig.mediaBase() + "/api/tv/revoke_all", "{}");
                } catch (Exception ignore) {}
                ui.post(() -> countText.setText("已配对设备: 0"));
            }, "revoke-all").start();
        });
        root.addView(revokeBtn, lpWrap());
    }

    private LinearLayout.LayoutParams lpWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private TextView subLine(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0xFF9AA5B5);
        t.setTextSize(18);
        t.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = lpWrap();
        lp.topMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    // ---------------- 生成 / 注册 ----------------

    private void generateAndRegister() {
        revoked = false;
        SecureRandom rnd = new SecureRandom();
        code = String.format(java.util.Locale.ROOT, "%06d", rnd.nextInt(1000000));
        final String codeToRegister = code;
        codeText.setText(code);
        remainS = CODE_TTL_S;
        ui.removeCallbacks(expireRun);
        ui.removeCallbacks(countPoll);
        ui.post(countPoll);
        ui.post(new ExpireRun(this));
        expireText.setText("有效期 5:00");

        new Thread(() -> {
            try {
                String host = BackendConfig.mediaBase().replace("http://", "");
                httpPost("/api/tv/pairing/register",
                        new JSONObject().put("device_id", "living_room_tv")
                                .put("code", codeToRegister).put("ttl", CODE_TTL_S));
                String qrUrl = BackendConfig.mediaBase() + "/api/remote/qr.png?code=" + codeToRegister
                        + "&host=" + java.net.URLEncoder.encode(host, "UTF-8");
                final Bitmap bmp = fetchBitmap(qrUrl);
                ui.post(() -> {
                    if (isFinishing() || revoked || !codeToRegister.equals(code)) return;
                    if (bmp != null) {
                        qrText.setVisibility(View.GONE);
                        ImageView iv = new ImageView(MobileRemotePairActivity.this);
                        iv.setImageBitmap(bmp);
                        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        qrFrame.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                    } else {
                        qrText.setText("二维码生成失败\n\n手机浏览器打开:\n" + BackendConfig.mediaBase()
                                + "/remote\n并输入上方 6 位配对码");
                        qrText.setTextSize(18);
                    }
                });
            } catch (Exception e) {
                ui.post(() -> qrText.setText("生成失败，请返回重试"));
            }
        }, "pair-code").start();
    }

    private Bitmap fetchBitmap(String url) throws Exception {
        HttpURLConnection c = BackendConfig.open(url);
        c.setConnectTimeout(4000);
        c.setReadTimeout(15000);
        int rc = c.getResponseCode();
        if (rc >= 400) return null;
        java.io.InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        c.disconnect();
        return BitmapFactory.decodeByteArray(bos.toByteArray(), 0, bos.size());
    }

    private void httpPost(String path, JSONObject body) throws Exception {
        HttpURLConnection c = BackendConfig.open(BackendConfig.mediaBase() + path);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(4000);
        c.setReadTimeout(10000);
        byte[] out = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Content-Length", String.valueOf(out.length));
        c.getOutputStream().write(out);
        int status = c.getResponseCode();
        c.disconnect();
        if (status != 200) throw new java.io.IOException("Pairing request failed: HTTP " + status);
    }

    // ---------------- 倒计时 / 已配对数量 ----------------

    private void setCount(int n) {
        countText.setText("已配对设备: " + n);
        revokeBtn.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
    }

    /** 由 ExpireRun 每秒调用: 配对码倒计时; 过期自动生成新码+新二维码 (屏幕上的码永远可扫) */
    public void expireTick() {
        if (isFinishing()) return;
        if (remainS > 0) {
            remainS--;
            expireText.setText("有效期 " + (remainS / 60) + ":" + String.format("%02d", remainS % 60));
            if (remainS > 0) {
                ui.postDelayed(new ExpireRun(this), 1000);
            } else {
                revokeCode();
                qrFrame.removeAllViews();
                qrText = new TextView(this);
                qrText.setText("生成中…");
                qrText.setTextColor(0xFF9AA5B5);
                qrText.setTextSize(24);
                qrText.setGravity(Gravity.CENTER);
                qrFrame.addView(qrText, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                generateAndRegister();
            }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (revoked && code.length() > 0) {
            expireText.setText("已失效，请返回重新进入");
            qrText.setText("已过期");
        }
    }

    /** 由 PairedCountPoll 调用 (后台线程) */
    public void pollPairedCountOnce() {
        try {
            String r = RemoteBridge.httpGet(BackendConfig.mediaBase() + "/api/tv/paired/count", 8000);
            final int n = new JSONObject(r).optInt("count", -1);
            if (n >= 0) ui.post(() -> setCount(n));
            ui.post(() -> statusText.setText("客厅电视 · 手机遥控就绪"));
        } catch (Exception ignore) {}
        if (!isFinishing()) ui.postDelayed(countPoll, 4000);
    }

    // ---------------- 退出即 revoke ----------------

    @Override protected void onPause() {
        super.onPause();
        revokeCode();   // P5: 离开页面, 未使用配对码立即失效
    }

    private void revokeCode() {
        if (revoked || code.isEmpty()) return;
        revoked = true;
        try {
            httpPost("/api/tv/pairing/revoke", new JSONObject().put("code", code));
        } catch (Exception ignore) {}
    }

    @Override public void onBackPressed() {
        revokeCode();
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(expireRun);
        ui.removeCallbacks(countPoll);
        revokeCode();
    }
}
