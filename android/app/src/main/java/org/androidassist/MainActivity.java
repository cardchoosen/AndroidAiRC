package org.androidassist;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity {
    private static final int INK = 0xff14233b;
    private static final int MUTED = 0xff536276;
    private static final int BACKGROUND = 0xfff4f7fb;
    private static final int BORDER = 0xffdce4ee;
    private static final int WHITE = 0xffffffff;
    private static final AtomicBoolean PAIRING_REQUEST = new AtomicBoolean();

    private SharedPreferences prefs;
    private EditText address;
    private EditText code;
    private TextView status;
    private TextView rootStatus;
    private TextView adbStatus;
    private EditText adbPort;
    private Switch remote;
    private Button pairButton;
    private boolean showingControls;
    private boolean updatingSwitch;
    private boolean resetting;
    private boolean verifying;
    private int rootRequest;
    private String pairingNotice = "输入中继地址和来自控制端的一次性配对码。";
    private final SharedPreferences.OnSharedPreferenceChangeListener pairingChanged =
            (preferences, key) -> {
                if ("token".equals(key) && showingControls != DevicePairing.exists(preferences)) {
                    render();
                }
            };

    @Override public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        prefs = getSharedPreferences("device", MODE_PRIVATE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        render();
        var controller = getWindow().getInsetsController();
        if (controller != null) {
            int appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(appearance, appearance);
        }
    }

    @Override public void onStart() {
        super.onStart();
        prefs.registerOnSharedPreferenceChangeListener(pairingChanged);
    }

    @Override public void onStop() {
        prefs.unregisterOnSharedPreferenceChangeListener(pairingChanged);
        super.onStop();
    }

    @Override public void onResume() {
        super.onResume();
        if (showingControls != DevicePairing.exists(prefs)) render();
        if (showingControls) {
            refreshControls();
            verifyPairing();
        }
    }

    private void render() {
        showingControls = DevicePairing.exists(prefs);
        LinearLayout content = column();
        int padding = dp(24);
        content.setPadding(padding, dp(20), padding, padding);
        addBrand(content);
        if (showingControls) {
            addControls(content);
        } else {
            addPairing(content);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setFillViewport(true);
        scroll.setFocusableInTouchMode(true);
        scroll.addView(content);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        setContentView(scroll);
        scroll.requestFocus();
    }

    private void addBrand(LinearLayout content) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(24));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int size = dp(40);
        var iconLayout = new LinearLayout.LayoutParams(size, size);
        iconLayout.setMarginEnd(dp(12));
        header.addView(icon, iconLayout);
        header.addView(label(getString(R.string.app_name), 25, INK, true));
        content.addView(header);
    }

    private void addPairing(LinearLayout content) {
        var card = section(content, "配对手机");
        status = supporting(card, pairingNotice);
        address = field(card, "中继地址", "https://服务器/phone-control",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(prefs.getString("server", ""));
        code = field(card, "配对码", "一次性配对码",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setSaveEnabled(false);
        pairButton = button(card, "配对并进入", true, this::pair);
    }

    private void addControls(LinearLayout content) {
        var controls = section(content, "远程协助");
        remote = new Switch(this);
        remote.setText("允许远程协助");
        remote.setTextColor(INK);
        remote.setTextSize(16);
        remote.setMinHeight(dp(52));
        controls.addView(remote);
        remote.setOnCheckedChangeListener((view, checked) -> {
            if (updatingSwitch) return;
            if (resetting) {
                updateSwitch(false);
                return;
            }
            if (checked) {
                start();
            } else {
                pauseRemote();
                status.setText("远程协助已关闭");
            }
        });
        status = supporting(controls, "");
        button(controls, "打开无障碍设置", false,
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        var pairing = section(content, "已配对");
        supporting(pairing, prefs.getString("server", ""));
        button(pairing, "重新配对", false, this::showRePairDialog);

        var advanced = section(content, "高级设置");
        var detail = column();
        detail.setVisibility(View.GONE);
        Button toggle = button(advanced, "展开 ADB 和 Root", false, null);
        toggle.setOnClickListener(view -> {
            boolean expand = detail.getVisibility() != View.VISIBLE;
            detail.setVisibility(expand ? View.VISIBLE : View.GONE);
            toggle.setText(expand ? "收起 ADB 和 Root" : "展开 ADB 和 Root");
        });
        advanced.addView(detail);
        adbPort = field(detail, "ADB 调试端口", "本机端口（如 5555）", InputType.TYPE_CLASS_NUMBER);
        int saved = prefs.getInt("adb_port", 0);
        if (saved != 0) adbPort.setText(Integer.toString(saved));
        adbStatus = supporting(detail, "");
        button(detail, "允许 ADB 隧道", false, this::configureAdb);
        button(detail, "关闭 ADB 隧道", false, () -> {
            prefs.edit().remove("adb_port").apply();
            if (AssistService.current != null) AssistService.current.closeAdb();
            showAdbStatus();
        });
        rootStatus = supporting(detail, "");
        button(detail, "允许 Root 操作", false, this::enableRoot);
        button(detail, "关闭 Root 操作", false, () -> {
            rootRequest++;
            prefs.edit().remove("root_enabled").apply();
            showRootStatus();
        });
        refreshControls();
    }

    private void refreshControls() {
        boolean enabled = prefs.getBoolean("remote_enabled", false);
        updateSwitch(enabled);
        showRootStatus();
        showAdbStatus();
        if (resetting) {
            status.setText("正在解除旧配对…");
        } else if (AssistService.current == null) {
            status.setText("先启用无障碍服务，再开启远程协助。");
        } else if (enabled) {
            status.setText("远程协助已开启。手机亮屏解锁时可操作。");
        } else {
            status.setText("远程协助已关闭。");
        }
    }

    private void verifyPairing() {
        if (verifying || resetting) return;
        String server = prefs.getString("server", "");
        String token = prefs.getString("token", "");
        verifying = true;
        new Thread(() -> {
            try {
                Api.post(server, token, "/phone/pairing-status", Api.object());
            } catch (Api.Failure error) {
                if (error.status == 401) runOnUiThread(() -> clearPairing(token, "配对已失效，请输入新的配对码。"));
            } catch (Exception ignored) {
                // Keep the local pairing across transient network failures.
            } finally {
                runOnUiThread(() -> verifying = false);
            }
        }, "airc-pairing-status").start();
    }

    private void pair() {
        if (DevicePairing.exists(prefs)) return;
        final String server;
        try {
            server = Api.server(address.getText().toString());
        } catch (IllegalArgumentException error) {
            status.setText("请输入有效的 HTTPS 中继地址。");
            return;
        }
        String pairing = code.getText().toString().trim();
        if (pairing.isEmpty()) {
            status.setText("请输入配对码。");
            return;
        }
        if (!PAIRING_REQUEST.compareAndSet(false, true)) {
            status.setText("正在配对…");
            return;
        }
        status.setText("正在配对…");
        pairButton.setEnabled(false);
        new Thread(() -> {
            try {
                String token = Api.post(server, "", "/pair", Api.object("code", pairing)).getString("token");
                if (token.isEmpty()) throw new IllegalStateException("empty token");
                prefs.edit().putString("server", server).putString("token", token)
                        .putBoolean("remote_enabled", false).apply();
                runOnUiThread(() -> {
                    if (visible() && !showingControls) render();
                });
            } catch (Exception error) {
                String message = pairingError(error);
                runOnUiThread(() -> {
                    if (visible() && !showingControls) {
                        status.setText(message);
                    }
                });
            } finally {
                PAIRING_REQUEST.set(false);
                runOnUiThread(() -> {
                    if (visible() && !showingControls) pairButton.setEnabled(true);
                });
            }
        }, "airc-pair").start();
    }

    private static String pairingError(Exception error) {
        return switch (error.getMessage() == null ? "" : error.getMessage()) {
            case "pairing_code_invalid" -> "配对码错误或已过期，请重新获取。";
            case "device_already_paired" -> "此中继已有配对设备。请先解除原配对。";
            case "pairing_rate_limited" -> "尝试次数过多，请稍后再试。";
            default -> "配对失败，请检查中继地址和网络。";
        };
    }

    private void showRePairDialog() {
        if (resetting) return;
        new AlertDialog.Builder(this)
                .setTitle("重新配对")
                .setMessage("解除配对会结束远程协助。回到配对页后，需要输入新的配对码。")
                .setNegativeButton("取消", null)
                .setPositiveButton("解除配对", (dialog, button) -> unpair())
                .show();
    }

    private void unpair() {
        String server = prefs.getString("server", "");
        String token = prefs.getString("token", "");
        resetting = true;
        pauseRemote();
        refreshControls();
        new Thread(() -> {
            try {
                Api.post(server, token, "/phone/unpair", Api.object());
                runOnUiThread(() -> clearPairing(token, "旧配对已解除。请输入新的配对码。"));
            } catch (Api.Failure error) {
                if (error.status == 401) {
                    runOnUiThread(() -> clearPairing(token, "旧配对已失效。请输入新的配对码。"));
                } else {
                    runOnUiThread(() -> showResetFallback(token));
                }
            } catch (Exception error) {
                runOnUiThread(() -> showResetFallback(token));
            }
        }, "airc-unpair").start();
    }

    private void showResetFallback(String token) {
        resetting = false;
        if (!visible() || !token.equals(prefs.getString("token", ""))) return;
        refreshControls();
        new AlertDialog.Builder(this)
                .setTitle("中继未确认解除")
                .setMessage("你可以稍后重试，或先清除手机上的配对记录。继续用原中继时，请在控制端先撤销旧配对。")
                .setNegativeButton("保留配对", null)
                .setPositiveButton("仅清除本机记录", (dialog, button) ->
                        clearPairing(token, "请输入中继地址和新的配对码。"))
                .show();
    }

    private void clearPairing(String token, String notice) {
        if (!token.equals(prefs.getString("token", ""))) return;
        resetting = false;
        rootRequest++;
        pairingNotice = notice;
        pauseRemote();
        DevicePairing.clear(prefs, token);
        if (visible() && showingControls) render();
    }

    private void pauseRemote() {
        prefs.edit().putBoolean("remote_enabled", false).apply();
        if (AssistService.current != null) AssistService.current.stop();
    }

    private void start() {
        AssistService service = AssistService.current;
        if (!DevicePairing.exists(prefs)) {
            render();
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

    private void enableRoot() {
        String token = prefs.getString("token", "");
        if (resetting || token.isEmpty()) return;
        if (prefs.getBoolean("root_enabled", false)) {
            showRootStatus();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("允许已配对的控制端使用 Root？")
                .setMessage("控制端可安装或卸载应用、管理系统状态并操作界面。你可以随时关闭 Root 操作。")
                .setNegativeButton("取消", null)
                .setPositiveButton("继续授权", (dialog, button) -> {
                    int request = ++rootRequest;
                    rootStatus.setText("请在手机的 Root 管理器中授权 AndroidAiRC…");
                    new Thread(() -> {
                        boolean available = RootAccess.probe(25000).optBoolean("available");
                        runOnUiThread(() -> {
                            if (!visible() || request != rootRequest || resetting
                                    || !token.equals(prefs.getString("token", ""))) return;
                            if (available) {
                                prefs.edit().putBoolean("root_enabled", true).apply();
                                showRootStatus();
                            } else {
                                rootStatus.setText("没有获得 Root 授权，请检查手机的 Root 管理器。");
                            }
                        });
                    }, "airc-root-authorization").start();
                }).show();
    }

    private void configureAdb() {
        String token = prefs.getString("token", "");
        if (resetting || token.isEmpty()) return;
        int port;
        try {
            port = Integer.parseInt(adbPort.getText().toString().trim());
            if (port < 1024 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException error) {
            adbStatus.setText("请输入 Android 调试服务端口（1024–65535）。");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("允许 ADB 调试连接？")
                .setMessage("已配对的控制端可以连接这台手机的调试端口。Android 仍会检查调试授权。")
                .setNegativeButton("取消", null)
                .setPositiveButton("允许", (dialog, button) -> {
                    if (resetting || !token.equals(prefs.getString("token", ""))) return;
                    prefs.edit().putInt("adb_port", port).apply();
                    if (AssistService.current != null) AssistService.current.closeAdb();
                    showAdbStatus();
                }).show();
    }

    private void showAdbStatus() {
        int port = prefs.getInt("adb_port", 0);
        adbStatus.setText(port == 0 ? "ADB 隧道已关闭。" : "ADB 隧道已允许。本机端口：" + port);
    }

    private void showRootStatus() {
        rootStatus.setText(prefs.getBoolean("root_enabled", false) ? "Root 操作已允许。" : "Root 操作已关闭。");
    }

    private void showStatus(String message) {
        if (!visible() || !showingControls || resetting) return;
        boolean enabled = prefs.getBoolean("remote_enabled", false);
        updateSwitch(enabled);
        if (enabled) status.setText(message);
    }

    private void updateSwitch(boolean enabled) {
        updatingSwitch = true;
        remote.setChecked(enabled);
        updatingSwitch = false;
    }

    private boolean visible() {
        return !isFinishing() && !isDestroyed();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private GradientDrawable background(int fill, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private LinearLayout section(LinearLayout content, String title) {
        LinearLayout card = column();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(background(WHITE, 18, BORDER));
        var layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(14);
        content.addView(card, layout);
        card.addView(label(title, 20, INK, true));
        return card;
    }

    private TextView supporting(LinearLayout layout, String text) {
        TextView view = label(text, 14, MUTED, false);
        view.setPadding(0, dp(8), 0, dp(8));
        layout.addView(view);
        return view;
    }

    private EditText field(LinearLayout layout, String title, String hint, int inputType) {
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        TextView label = label(title, 14, INK, true);
        label.setLabelFor(field.getId());
        label.setPadding(0, dp(7), 0, dp(5));
        layout.addView(label);
        field.setSingleLine(true);
        field.setTextSize(15);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setInputType(inputType);
        field.setHint(hint);
        field.setBackground(background(0xfffafcff, 10, BORDER));
        field.setPadding(dp(12), 0, dp(12), 0);
        field.setMinHeight(dp(48));
        var fieldLayout = new LinearLayout.LayoutParams(-1, -2);
        fieldLayout.bottomMargin = dp(8);
        layout.addView(field, fieldLayout);
        return field;
    }

    private Button button(LinearLayout layout, String text, boolean primary, Runnable action) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(15);
        button.setTextColor(primary ? WHITE : INK);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(primary ? 0x33ffffff : 0x2414233b),
                background(primary ? INK : 0xffedf3f8, 10, 0), null));
        if (action != null) button.setOnClickListener(view -> action.run());
        var buttonLayout = new LinearLayout.LayoutParams(-1, -2);
        buttonLayout.topMargin = dp(8);
        layout.addView(button, buttonLayout);
        return button;
    }
}
