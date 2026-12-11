package org.androidassist;

import android.content.SharedPreferences;

final class DevicePairing {
    static boolean exists(SharedPreferences prefs) {
        return !prefs.getString("server", "").isEmpty() && !prefs.getString("token", "").isEmpty();
    }

    static synchronized void clear(SharedPreferences prefs, String token) {
        if (!prefs.getString("token", "").equals(token)) return;
        prefs.edit().remove("token").remove("adb_port").remove("root_enabled")
                .putBoolean("remote_enabled", false).apply();
    }
}
