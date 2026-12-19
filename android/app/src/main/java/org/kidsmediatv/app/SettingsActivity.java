package org.kidsmediatv.app;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class SettingsActivity extends Activity {
    private static final int MIC_REQUEST = 1;
    private LinearLayout form;
    private EditText host, asrPort, brainPort, mediaPort, asrToken, brainToken, mediaToken;
    private CheckBox adb, voice;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        BackendConfig.load(this);
        BackendConfig.Settings current = BackendConfig.settings();
        form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int inset = (int) (24 * getResources().getDisplayMetrics().density);
        form.setPadding(inset, inset, inset, inset);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        setContentView(scroll);

        label("连接电脑");
        TextView message = new TextView(this);
        message.setText("正在搜索同一家庭网络中的电脑…");
        form.addView(message);
        EditText address = field("电脑地址（请核对电脑窗口，可手填）", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText code = field("电脑上显示的六位配对码", "", InputType.TYPE_CLASS_NUMBER);
        code.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(6)});
        Button keypad = new Button(this);
        keypad.setText("用遥控器输入配对码");
        keypad.setOnClickListener(v -> showPairingKeypad(code));
        form.addView(keypad);
        Button pair = new Button(this);
        pair.setText("连接并保存");
        form.addView(pair);
        pair.setOnClickListener(v -> {
            String pc = value(address);
            String digits = value(code);
            if (!android.util.Patterns.IP_ADDRESS.matcher(pc).matches() || pc.contains(":")) {
                address.requestFocus();
                address.setError("请输入电脑端显示的 IPv4 地址");
                return;
            }
            if (!digits.matches("[0-9]{6}")) {
                code.setError("请输入六位数字");
                return;
            }
            pair.setEnabled(false);
            message.setText("正在连接…");
            new Thread(() -> {
                try {
                    org.json.JSONObject result = ComputerPairing.exchange(pc, digits);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        host.setText(pc);
                        adb.setChecked(false);
                        applyService(result.optJSONObject("media"), mediaPort, mediaToken);
                        applyService(result.optJSONObject("asr"), asrPort, asrToken);
                        applyService(result.optJSONObject("brain"), brainPort, brainToken);
                        pair.setEnabled(true);
                        save(true);
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        pair.setEnabled(true);
                        message.setText(error instanceof SecurityException
                                ? "配对码错误或已过期，请在电脑端换码"
                                : "未连接，请核对地址和电脑端家庭网络权限");
                    });
                }
            }, "pair-tv").start();
        });
        new Thread(() -> {
            try {
                String pc = ComputerPairing.discover();
                runOnUiThread(() -> {
                    if (value(address).isEmpty()) address.setText(pc);
                    message.setText("请核对电脑地址，再输入配对码");
                });
            } catch (Exception error) {
                runOnUiThread(() -> message.setText("请手填电脑端显示的地址，或检查家庭网络权限"));
            }
        }, "discover-pc").start();
        label("已配对设备与高级设置");
        host = field("后端主机名或 IPv4", current.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        mediaPort = portField("媒体端口", current.mediaPort);
        mediaToken = tokenField("媒体令牌（run/media.token）", current.mediaToken);
        asrPort = portField("识别端口", current.asrPort);
        asrToken = tokenField("识别令牌（run/asr.token）", current.asrToken);
        brainPort = portField("编排端口", current.brainPort);
        brainToken = tokenField("编排令牌（run/brain.token）", current.brainToken);
        adb = checkbox("使用 adb reverse 调试", current.adb);
        voice = checkbox("启用语音唤醒", current.voice);
        label("启用后，电视会在应用启动期间收音，将检测到的片段发给所配置的后端判断唤醒词。");
        Button save = new Button(this);
        save.setText("保存并返回");
        save.setOnClickListener(v -> save(true));
        form.addView(save);
        keypad.requestFocus();
    }

    private void showPairingKeypad(EditText code) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        TextView value = new TextView(this);
        value.setTextSize(24);
        value.setMinLines(1);
        panel.addView(value);
        StringBuilder digits = new StringBuilder();
        for (String[] row : new String[][]{{"1","2","3"}, {"4","5","6"}, {"7","8","9"}, {"删除","0"}}) {
            LinearLayout keys = new LinearLayout(this);
            panel.addView(keys);
            for (String key : row) {
                Button button = new Button(this);
                button.setText(key);
                keys.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
                button.setOnClickListener(v -> {
                    if ("删除".equals(key)) {
                        if (digits.length() > 0) digits.deleteCharAt(digits.length() - 1);
                    } else if (digits.length() < 6) digits.append(key);
                    value.setText(digits.toString());
                });
            }
        }
        new android.app.AlertDialog.Builder(this).setTitle("输入六位配对码")
                .setView(panel).setNegativeButton("取消", null)
                .setPositiveButton("填入", (dialog, which) -> code.setText(digits.toString())).show();
    }

    private void applyService(org.json.JSONObject service, EditText port, EditText token) {
        port.setText(service.optString("port"));
        token.setText(service.optString("token"));
    }

    private void label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        form.addView(view);
    }

    private EditText field(String title, String value, int type) {
        EditText view = new EditText(this);
        view.setSingleLine(true);
        view.setInputType(type);
        view.setText(value);
        view.setHint(title);
        view.setContentDescription(title);
        label(title);
        form.addView(view);
        return view;
    }

    private EditText portField(String title, int value) {
        return field(title, String.valueOf(value), InputType.TYPE_CLASS_NUMBER);
    }

    private EditText tokenField(String title, String value) {
        return field(title, value, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    }

    private CheckBox checkbox(String text, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        box.setChecked(checked);
        form.addView(box);
        return box;
    }

    private static String value(EditText field) { return field.getText().toString().trim(); }

    private static int port(EditText field) {
        int result = Integer.parseInt(value(field));
        if (result < 1 || result > 65535) throw new NumberFormatException();
        return result;
    }

    private void save(boolean requestPermission) {
        String address = value(host);
        if (adb.isChecked() && address.isEmpty()) address = "127.0.0.1";
        if (!address.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")) {
            host.setError("请输入主机名或 IPv4 地址");
            return;
        }
        int asr, brain, media;
        try {
            asr = port(asrPort);
            brain = port(brainPort);
            media = port(mediaPort);
            if (asr == brain || asr == media || brain == media) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            Toast.makeText(this, "三个端口须各不相同，范围为 1–65535", Toast.LENGTH_LONG).show();
            return;
        }
        if (voice.isChecked() && value(asrToken).isEmpty()) {
            asrToken.setError("请填写识别令牌");
            return;
        }
        if (requestPermission && voice.isChecked() && Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            return;
        }
        BackendConfig.save(this, new BackendConfig.Settings(adb.isChecked(), address, asr, brain, media,
                value(asrToken), value(brainToken), value(mediaToken), voice.isChecked()));
        LibraryApi.clearCache(this);
        AppCore.get(this).resetBackendClients();
        AssistantService.start(this);
        setResult(RESULT_OK);
        finish();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != MIC_REQUEST) return;
        voice.setChecked(results.length != 0 && results[0] == PackageManager.PERMISSION_GRANTED);
        if (!voice.isChecked()) {
            Toast.makeText(this, "语音未启用，仍可浏览和播放媒体", Toast.LENGTH_LONG).show();
        }
        save(false);
    }
}
