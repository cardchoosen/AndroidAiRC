package org.androidassist;

import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.json.JSONObject;

final class RootAccess {
    private static final int MAX_OUTPUT = 24 * 1024;
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)*");
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+");
    private static final Pattern DOWNLOAD_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,119}");
    private static final String DOWNLOADS = "/sdcard/Download/AndroidAssist";

    static JSONObject probe(long timeout) {
        JSONObject status = execute("id -u", null, timeout, () -> true);
        return Api.object("ok", true, "available",
                status.optBoolean("ok") && "0".equals(status.optString("output").trim()));
    }

    static JSONObject action(JSONObject job, BooleanSupplier allowed) {
        String action = job.optString("action");
        String name = job.optString("target");
        int value = job.optInt("value", -1);
        String command;
        switch (action) {
            case "device_info":
                command = "/system/bin/getprop ro.product.manufacturer; /system/bin/getprop ro.product.model; "
                        + "/system/bin/getprop ro.build.version.release; /system/bin/getprop ro.build.version.sdk";
                break;
            case "battery":
                command = "/system/bin/dumpsys battery";
                break;
            case "storage":
                command = "/system/bin/df -h /data /sdcard";
                break;
            case "network":
                command = "/system/bin/ip -brief address";
                break;
            case "list_apps":
                command = "/system/bin/pm list packages";
                break;
            case "list_user_apps":
                command = "/system/bin/pm list packages -3";
                break;
            case "app_info":
                if (!PACKAGE.matcher(name).matches()) return error("invalid_package");
                command = "/system/bin/dumpsys package " + name;
                break;
            case "launch":
                if (!PACKAGE.matcher(name).matches()) return error("invalid_package");
                JSONObject resolved = execute("/system/bin/cmd package resolve-activity --brief "
                        + "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER " + name, null, 2500, allowed);
                if (!resolved.optBoolean("ok")) return resolved;
                String output = resolved.optString("output").trim();
                String component = output.substring(output.lastIndexOf('\n') + 1).trim();
                if (!component.startsWith(name + "/") || !COMPONENT.matcher(component).matches()) return error("app_unavailable");
                command = "/system/bin/am start -W -n '" + component + "'";
                break;
            case "force_stop":
            case "uninstall":
            case "clear_app_data":
                if (!PACKAGE.matcher(name).matches() || "org.androidassist".equals(name)) return error("invalid_package");
                if ("force_stop".equals(action)) command = "/system/bin/am force-stop " + name;
                else if ("uninstall".equals(action)) command = "/system/bin/pm uninstall --user 0 " + name;
                else command = "/system/bin/pm clear --user 0 " + name;
                break;
            case "home":
                command = "/system/bin/input keyevent KEYCODE_HOME";
                break;
            case "back":
                command = "/system/bin/input keyevent KEYCODE_BACK";
                break;
            case "recents":
                command = "/system/bin/input keyevent KEYCODE_APP_SWITCH";
                break;
            case "wake_screen":
                command = "/system/bin/input keyevent KEYCODE_WAKEUP";
                break;
            case "sleep_screen":
                command = "/system/bin/input keyevent KEYCODE_SLEEP";
                break;
            case "volume_up":
                command = "/system/bin/input keyevent KEYCODE_VOLUME_UP";
                break;
            case "volume_down":
                command = "/system/bin/input keyevent KEYCODE_VOLUME_DOWN";
                break;
            case "media_volume":
                if (value < 0 || value > 30) return error("invalid_volume");
                command = "/system/bin/cmd media_session volume --stream 3 --set " + value;
                break;
            case "wifi_status":
                command = "/system/bin/cmd wifi status";
                break;
            case "wifi_on":
                command = "/system/bin/svc wifi enable";
                break;
            case "wifi_off":
                command = "/system/bin/svc wifi disable";
                break;
            case "downloads":
                command = "/system/bin/mkdir -p " + DOWNLOADS + " && /system/bin/ls -la " + DOWNLOADS;
                break;
            case "download_info":
                if (!DOWNLOAD_NAME.matcher(name).matches()) return error("invalid_download_name");
                command = "/system/bin/stat " + DOWNLOADS + "/" + name;
                break;
            default:
                return error("unknown_root_action");
        }
        return execute(command, null, 6500, allowed);
    }

    static JSONObject install(File apk, BooleanSupplier allowed) {
        return execute("/system/bin/pm install -r -S " + apk.length(), apk, 110000, allowed);
    }

    private static JSONObject execute(String command, File stdin, long timeout, BooleanSupplier allowed) {
        if (!allowed.getAsBoolean()) return error("root_disabled_on_phone");
        Process process;
        try {
            process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
        } catch (IOException failure) {
            return error("root_not_available");
        }
        var output = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (var stream = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    int allowedBytes = Math.min(count, MAX_OUTPUT - output.size());
                    if (allowedBytes > 0) output.write(buffer, 0, allowedBytes);
                }
            } catch (IOException ignored) {
            }
        }, "assist-root-output");
        reader.setDaemon(true);
        reader.start();
        Thread writer = new Thread(() -> {
            try (var destination = process.getOutputStream()) {
                if (stdin != null) {
                    try (var source = new FileInputStream(stdin)) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while (allowed.getAsBoolean() && (count = source.read(buffer)) != -1) {
                            destination.write(buffer, 0, count);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "assist-root-input");
        writer.setDaemon(true);
        writer.start();
        long end = SystemClock.elapsedRealtime() + timeout;
        try {
            while (allowed.getAsBoolean() && SystemClock.elapsedRealtime() < end) {
                if (!process.waitFor(200, TimeUnit.MILLISECONDS)) continue;
                reader.join(500);
                int exitCode = process.exitValue();
                String text = output.toString(StandardCharsets.UTF_8.name()).trim();
                return Api.object("ok", exitCode == 0, "exit", exitCode, "output", text,
                        "truncated", output.size() == MAX_OUTPUT);
            }
            return error(allowed.getAsBoolean() ? "root_result_unconfirmed" : "root_disabled_on_phone");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return error("root_interrupted");
        } catch (IOException failure) {
            return error("root_output_unavailable");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static JSONObject error(String reason) {
        return Api.object("ok", false, "error", reason);
    }
}
