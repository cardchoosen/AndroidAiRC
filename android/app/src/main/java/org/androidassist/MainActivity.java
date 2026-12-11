package org.androidassist;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.lang.ref.WeakReference;

public final class MainActivity extends Activity {
    private EditText address;
    private EditText code;
    private TextView status;
    private SharedPreferences prefs;
    private Switch remote;
    private boolean updatingSwitch;
    private EditText adbPort;
    private TextView rootStatus;
    private int rootRequest;

    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        prefs = getSharedPreferences("device", MODE_PRIVATE);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding + 30, padding, padding);
        TextView title = new TextView(this);
        title.setText("AndroidAiRC");
        title.setTextSize(28);
        content.addView(title);
        address = new EditText(this);
        address.setHint("https://服务器/phone-control");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(prefs.getString("server", ""));
        content.addView(address);
        code = new EditText(this);
        code.setHint("一次性配对码");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        content.addView(code);
        button(content, "配对", this::pair);
        button(content, "打开无障碍设置", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        remote = new Switch(this);
        remote.setText("允许远程协助");
        remote.setChecked(prefs.getBoolean("remote_enabled", false));
        remote.setOnCheckedChangeListener((view, checked) -> {
            if (updatingSwitch) return;
            if (checked) {
                start();
            } else {
                prefs.edit().putBoolean("remote_enabled", false).apply();
                if (AssistService.current != null) AssistService.current.stop();
                status.setText("远程协助已关闭");
            }
        });
        content.addView(remote);
        status = new TextView(this);
        status.setPadding(0, padding, 0, 0);
        content.addView(status);
        adbPort = new EditText(this);
        adbPort.setHint("本机 ADB 调试端口（如 5555）");
        adbPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        int savedPort = prefs.getInt("adb_port", 0);
        if (savedPort != 0) adbPort.setText(Integer.toString(savedPort));
        content.addView(adbPort);
        button(content, "允许 ADB 隧道", this::configureAdb);
        button(content, "关闭 ADB 隧道", () -> {
            prefs.edit().remove("adb_port").apply();
            if (AssistService.current != null) AssistService.current.closeAdb();
            status.setText("ADB 隧道已关闭");
        });
        rootStatus = new TextView(this);
        rootStatus.setPadding(0, padding, 0, 0);
        content.addView(rootStatus);
        button(content, "允许 Root 操作", this::enableRoot);
        button(content, "关闭 Root 操作", () -> {
            rootRequest++;
            prefs.edit().remove("root_enabled").apply();
            showRootStatus();
        });
        ScrollView view = new ScrollView(this);
        view.setFillViewport(true);
        view.addView(content);
        setContentView(view);
    }

    @Override public void onResume() {
        super.onResume();
        boolean enabled = prefs.getBoolean("remote_enabled", false);
        updateSwitch(enabled);
        showRootStatus();
        if (!prefs.contains("token")) {
            status.setText("先输入服务器地址和配对码。");
        } else if (enabled && AssistService.current == null) {
            status.setText("请在无障碍设置中启用 AndroidAiRC。");
        } else if (enabled) {
            status.setText("远程协助已开启。设备亮屏解锁时可操作。");
        } else {
            status.setText("手机已配对。打开远程协助后，AI 可以查看屏幕并操作。");
        }
    }

    private void button(LinearLayout layout, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        layout.addView(button);
    }

    private void pair() {
        if (prefs.getBoolean("remote_enabled", false)) {
            status.setText("请先关闭远程协助。");
            return;
        }
        final String server;
        try {
            server = Api.server(address.getText().toString());
        } catch (IllegalArgumentException error) {
            status.setText(error.getMessage());
            return;
        }
        String pairing = code.getText().toString().trim();
        if (pairing.isEmpty()) {
            status.setText("请输入配对码。");
            return;
        }
        status.setText("正在配对…");
        new Thread(() -> {
            try {
                String token = Api.post(server, "", "/pair", Api.object("code", pairing)).getString("token");
                prefs.edit().putString("server", server).putString("token", token).apply();
                runOnUiThread(() -> {
                    code.setText("");
                    status.setText("配对成功。请开启无障碍服务后开始协助。");
                });
            } catch (Exception error) {
                runOnUiThread(() -> status.setText("配对失败：" + error.getMessage()));
            }
        }, "assist-pair").start();
    }

    private void start() {
        AssistService service = AssistService.current;
        if (!prefs.contains("token")) {
            updateSwitch(false);
            status.setText("请先配对。");
        } else if (service == null) {
            updateSwitch(false);
            status.setText("请先在无障碍设置中启用 AndroidAiRC。");
        } else {
            prefs.edit().putBoolean("remote_enabled", true).apply();
            status.setText("远程协助已开启，正在连接…");
            WeakReference<MainActivity> activity = new WeakReference<>(this);
            service.start(prefs.getString("server", ""), prefs.getString("token", ""), message -> {
                MainActivity screen = activity.get();
                if (screen != null) screen.runOnUiThread(() -> screen.showStatus(message));
            });
        }
    }

    private void showRootStatus() {
        rootStatus.setText(prefs.getBoolean("root_enabled", false) ? "Root 操作已允许" : "Root 操作已关闭");
    }

    private void enableRoot() {
        if (!prefs.contains("token")) {
            rootStatus.setText("请先配对手机。");
            return;
        }
        if (prefs.getBoolean("root_enabled", false)) {
            showRootStatus();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("允许已配对的控制端使用 Root？")
                .setMessage("控制端可安装或卸载应用、管理系统状态并操作界面。你可以随时关闭 Root 操作。")
                .setNegativeButton("取消", null)
                .setPositiveButton("继续授权", (dialog, button) -> {
                    int request = ++rootRequest;
                    rootStatus.setText("请在手机的 Root 管理器中授权 AndroidAiRC…");
                    new Thread(() -> {
                        boolean available = RootAccess.probe(25000).optBoolean("available");
                        runOnUiThread(() -> {
                            if (isDestroyed() || isFinishing() || request != rootRequest) return;
                            if (available && prefs.contains("token")) {
                                prefs.edit().putBoolean("root_enabled", true).apply();
                                showRootStatus();
                            } else {
                                rootStatus.setText("没有获得 Root 授权，请检查手机的 Root 管理器。");
                            }
                        });
                    }, "assist-root-authorization").start();
                }).show();
    }

    private void configureAdb() {
        int port;
        try {
            port = Integer.parseInt(adbPort.getText().toString().trim());
            if (port < 1024 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException error) {
            status.setText("请输入 Android 调试服务的端口（1024–65535）。");
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("允许 ADB 调试连接？")
                .setMessage("已配对的控制端可以连接此手机的本机调试端口。Android 仍会检查调试授权。完成后可以在这里关闭隧道。")
                .setNegativeButton("取消", null)
                .setPositiveButton("允许", (dialog, button) -> {
                    prefs.edit().putInt("adb_port", port).apply();
                    if (AssistService.current != null) AssistService.current.closeAdb();
                    status.setText("已允许 ADB 隧道。本机端口：" + port);
                }).show();
    }

    private void showStatus(String message) {
        if (isDestroyed() || isFinishing()) return;
        boolean enabled = prefs.getBoolean("remote_enabled", false);
        updateSwitch(enabled);
        if (enabled || !prefs.contains("token")) status.setText(message);
    }

    private void updateSwitch(boolean enabled) {
        updatingSwitch = true;
        remote.setChecked(enabled);
        updatingSwitch = false;
    }
}
