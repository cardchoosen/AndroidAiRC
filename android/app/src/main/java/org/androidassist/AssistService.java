package org.androidassist;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.File;
import java.io.IOException;
import java.util.function.BooleanSupplier;

import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONObject;

public final class AssistService extends AccessibilityService {
    static volatile AssistService current;
    private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile Session active;
    private AdbBridge adb;
    private volatile String observation;
    private volatile long observedAt;
    private PhoneUi observedUi;
    private int width;
    private int height;

    private static final class Session {
        final String server;
        final String token;
        final String listener = UUID.randomUUID().toString();
        int retrySeconds = 1;
        boolean ready;

        Session(String server, String token) {
            this.server = server;
            this.token = token;
        }
    }

    @Override protected void onServiceConnected() {
        current = this;
        var prefs = getSharedPreferences("device", MODE_PRIVATE);
        String server = prefs.getString("server", "");
        String token = prefs.getString("token", "");
        if (prefs.getBoolean("remote_enabled", false) && !server.isEmpty() && !token.isEmpty()) {
            start(server, token, message -> {});
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        observation = null;
    }

    @Override public void onInterrupt() {
        // This service provides no spoken or haptic feedback to interrupt.
    }

    @Override public void onDestroy() {
        current = null;
        stop();
        worker.shutdown();
        super.onDestroy();
    }

    void start(String server, String token, Consumer<String> notify) {
        if (active != null) {
            notify.accept("远程协助已开启");
            return;
        }
        Session session = new Session(server, token);
        active = session;
        worker.execute(() -> poll(session, notify));
    }

    void stop() {
        Session session = active;
        active = null;
        observation = null;
        closeAdb();
        if (session != null && !worker.isShutdown()) worker.execute(() -> {
            try {
                request(session, "/phone/unlisten", Api.object("listener", session.listener));
            } catch (Exception ignored) {
                // Local actions are already blocked; presence expires if the server cannot be reached.
            }
        });
    }

    private JSONObject request(Session session, String path, JSONObject data) throws Exception {
        return Api.post(session.server, session.token, path, data);
    }

    private boolean live(Session session) {
        return active == session;
    }

    private void poll(Session session, Consumer<String> notify) {
        if (!live(session)) return;
        int delay = 0;
        try {
            JSONObject response = request(session, "/phone/listen", Api.object("listener", session.listener));
            if (!live(session)) return;
            if (!session.ready) {
                session.ready = true;
                notify.accept("远程协助已开启。你可以离开这个页面。");
            }
            session.retrySeconds = 1;
            JSONObject job = response.optJSONObject("job");
            if (job != null) {
                if ("adb_open".equals(job.optString("op"))) {
                    openAdb(session, job);
                } else if (job.optString("op").startsWith("root_")) {
                    complete(session, job, runRoot(session, job));
                } else {
                    complete(session, job, runAction(session, job));
                }
            }
        } catch (Exception error) {
            if (!live(session)) return;
            if (error instanceof Api.Failure && ((Api.Failure) error).status == 401) {
                active = null;
                closeAdb();
                getSharedPreferences("device", MODE_PRIVATE).edit()
                        .remove("token").remove("adb_port").remove("root_enabled").putBoolean("remote_enabled", false).apply();
                notify.accept("配对已撤销，请重新配对。");
                return;
            }
            if (session.ready) notify.accept("远程协助已开启，正在重新连接。");
            session.ready = false;
            delay = session.retrySeconds;
            session.retrySeconds = Math.min(delay * 2, 30);
        }
        if (live(session) && !worker.isShutdown()) {
            worker.schedule(() -> poll(session, notify), delay, TimeUnit.SECONDS);
        }
    }

    private JSONObject runRoot(Session session, JSONObject job) {
        var prefs = getSharedPreferences("device", MODE_PRIVATE);
        BooleanSupplier allowed = () -> live(session) && prefs.getBoolean("root_enabled", false);
        String op = job.optString("op");
        if ("root_status".equals(op)) {
            boolean enabled = allowed.getAsBoolean();
            boolean available = enabled && RootAccess.probe(3500).optBoolean("available");
            return Api.object("ok", true, "enabled", enabled, "available", available);
        }
        if (!allowed.getAsBoolean()) return RootAccess.error("root_disabled_on_phone");
        if ("root_action".equals(op)) return RootAccess.action(job, allowed);
        if (!"root_install".equals(op)) return RootAccess.error("unknown_root_operation");
        File apk = null;
        try {
            apk = File.createTempFile("staged-root-", ".apk", getCacheDir());
            Api.downloadApk(session.server, session.token, job, apk, allowed);
            JSONObject installed = RootAccess.install(apk, allowed);
            if (installed.optBoolean("ok") && !"Success".equals(installed.optString("output").trim())) {
                installed.put("ok", false);
                installed.put("error", "root_install_unconfirmed");
            }
            return installed;
        } catch (IOException failure) {
            String reason = failure.getMessage();
            if (reason != null && reason.matches("[a-z_]{3,60}")) return RootAccess.error(reason);
            return RootAccess.error("apk_transfer_failed");
        } catch (Exception failure) {
            return RootAccess.error("apk_transfer_failed");
        } finally {
            if (apk != null) apk.delete();
        }
    }

    private void complete(Session session, JSONObject job, JSONObject result) throws Exception {
        request(session, "/phone/result", Api.object("listener", session.listener,
                "id", job.getString("id"), "result", result));
    }

    synchronized void closeAdb() {
        if (adb != null) {
            adb.close();
            adb = null;
        }
    }

    private void openAdb(Session session, JSONObject job) throws Exception {
        int port = getSharedPreferences("device", MODE_PRIVATE).getInt("adb_port", 0);
        if (port == 0 || !live(session)) {
            complete(session, job, error("adb_disabled_on_phone"));
            return;
        }
        AdbBridge bridge;
        try {
            bridge = new AdbBridge(session.server, session.token, session.listener, job.getString("channel"), port);
        } catch (java.io.IOException failure) {
            complete(session, job, error("adb_device_port_unreachable"));
            return;
        }
        synchronized (this) {
            if (!live(session) || getSharedPreferences("device", MODE_PRIVATE).getInt("adb_port", 0) != port) {
                bridge.close();
                return;
            }
            closeAdb();
            adb = bridge;
        }
        try {
            complete(session, job, Api.object("ok", true));
            bridge.start();
        } catch (Exception failure) {
            bridge.close();
            throw failure;
        }
    }

    private JSONObject runAction(Session session, JSONObject job) {
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        ui.post(() -> {
            try {
                if (!live(session)) {
                    result.complete(error("session_ended"));
                    return;
                }
                String op = job.optString("op");
                if ("disconnect".equals(op)) {
                    result.complete(Api.object("ok", true));
                    return;
                }
                if (getSystemService(KeyguardManager.class).isDeviceLocked()
                        || !getSystemService(PowerManager.class).isInteractive()) {
                    result.complete(error("phone_locked_or_screen_off"));
                    return;
                }
                switch (op) {
                    case "observe":
                        screenshot(session, result);
                        return;
                    case "apps":
                        result.complete(PhoneUi.apps(this, job.optString("query").toLowerCase(Locale.ROOT)));
                        return;
                    case "home":
                        observation = null;
                        result.complete(Api.object("ok", performGlobalAction(GLOBAL_ACTION_HOME)));
                        return;
                    case "open_app":
                        observation = null;
                        result.complete(PhoneUi.open(this, job.optString("package"))
                                ? Api.object("ok", true) : error("app_unavailable"));
                        return;
                    case "ui":
                        result.complete(observeUi());
                        return;
                    default:
                        break;
                }
                String expected = job.optString("observation");
                if (observation == null || !observation.equals(expected)
                        || SystemClock.elapsedRealtime() - observedAt > 30000) {
                    result.complete(error("observation_stale"));
                    return;
                }
                observation = null;
                switch (op) {
                    case "tap":
                    case "long_press":
                    case "swipe":
                        if (observedUi == null) gesture(op, job, result);
                        else result.complete(error("screenshot_observation_required"));
                        break;
                    case "tap_node":
                        int node = job.optInt("node", -1);
                        if (observedUi != null && node >= 0 && node < observedUi.nodes.size()
                                && observedUi.nodes.get(node).click()) {
                            result.complete(Api.object("ok", true));
                        } else {
                            result.complete(error("node_unavailable"));
                        }
                        break;
                    case "back":
                        result.complete(Api.object("ok", performGlobalAction(GLOBAL_ACTION_BACK)));
                        break;
                    case "text":
                        result.complete(enterText(job.optString("text")));
                        break;
                    default:
                        result.complete(error("unknown_operation"));
                }
            } catch (RuntimeException exception) {
                result.complete(error("android_action_failed"));
            }
        });
        try {
            return result.get(8, TimeUnit.SECONDS);
        } catch (Exception exception) {
            return error("android_result_unconfirmed");
        }
    }

    private JSONObject observeUi() {
        observation = null;
        observedUi = null;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || PhoneUi.hidden(root)) return error("ui_unavailable");
        observedUi = new PhoneUi(root);
        observation = UUID.randomUUID().toString();
        observedAt = SystemClock.elapsedRealtime();
        return Api.object("ok", true, "observation", observation, "package", root.getPackageName(),
                "elements", observedUi.elements);
    }

    private void screenshot(Session session, CompletableFuture<JSONObject> result) {
        observedUi = null;
        observation = null;
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult screenshot) {
                try (HardwareBuffer buffer = screenshot.getHardwareBuffer()) {
                    if (!live(session)) {
                        result.complete(error("session_ended"));
                        return;
                    }
                    Bitmap original = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
                    if (original == null) {
                        result.complete(error("screen_unavailable"));
                        return;
                    }
                    try {
                        width = original.getWidth();
                        height = original.getHeight();
                        double scale = Math.min(1d, 1080d / Math.max(width, height));
                        Bitmap copy = original.copy(Bitmap.Config.ARGB_8888, false);
                        Bitmap preview = Bitmap.createScaledBitmap(copy,
                                Math.max(1, (int) (width * scale)), Math.max(1, (int) (height * scale)), true);
                        try {
                            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                            preview.compress(Bitmap.CompressFormat.JPEG, 78, jpeg);
                            String id = UUID.randomUUID().toString();
                            observation = id;
                            observedAt = SystemClock.elapsedRealtime();
                            result.complete(Api.object("ok", true, "observation", id,
                                    "width", preview.getWidth(), "height", preview.getHeight(),
                                    "image", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)));
                        } finally {
                            if (preview != copy) preview.recycle();
                            copy.recycle();
                        }
                    } finally {
                        original.recycle();
                    }
                } catch (RuntimeException error) {
                    result.complete(error("screen_unavailable"));
                }
            }

            @Override public void onFailure(int code) {
                result.complete(Api.object("ok", false, "error", "screen_unavailable", "android_code", code));
            }
        });
    }

    private void gesture(String op, JSONObject job, CompletableFuture<JSONObject> result) {
        double x = job.optDouble("x");
        double y = job.optDouble("y");
        double endX = "swipe".equals(op) ? job.optDouble("end_x") : x;
        double endY = "swipe".equals(op) ? job.optDouble("end_y") : y;
        if (!coordinate(x) || !coordinate(y) || !coordinate(endX) || !coordinate(endY)) {
            result.complete(error("invalid_coordinates"));
            return;
        }
        Path path = new Path();
        path.moveTo((float) (x * (width - 1)), (float) (y * (height - 1)));
        if ("swipe".equals(op)) path.lineTo((float) (endX * (width - 1)), (float) (endY * (height - 1)));
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, "long_press".equals(op) ? 700 : "tap".equals(op) ? 60 : 350))
                .build();
        if (!dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gesture) {
                result.complete(Api.object("ok", true));
            }
            @Override public void onCancelled(GestureDescription gesture) {
                result.complete(error("gesture_cancelled"));
            }
        }, ui)) result.complete(error("gesture_unavailable"));
    }

    private JSONObject enterText(String text) {
        AccessibilityNodeInfo focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused == null || !focused.isEditable() || PhoneUi.hidden(focused) || text.length() > 2000) {
            return error("field_unavailable");
        }
        Bundle values = new Bundle();
        values.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return Api.object("ok", focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, values));
    }

    private static boolean coordinate(double value) {
        return value >= 0d && value <= 1d;
    }

    private static JSONObject error(String reason) {
        return Api.object("ok", false, "error", reason);
    }
}
