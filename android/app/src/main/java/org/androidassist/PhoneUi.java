package org.androidassist;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Build;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

final class PhoneUi {
    static final class Node {
        final AccessibilityNodeInfo info;
        final String label;
        final String description;

        Node(AccessibilityNodeInfo info) {
            this.info = info;
            label = clipped(info.getText());
            description = clipped(info.getContentDescription());
        }

        boolean click() {
            return info.refresh() && info.isVisibleToUser() && info.isEnabled() && info.isClickable()
                    && !hidden(info) && label.equals(clipped(info.getText()))
                    && description.equals(clipped(info.getContentDescription()))
                    && info.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
    }

    final List<Node> nodes = new ArrayList<>();
    final JSONArray elements = new JSONArray();

    PhoneUi(AccessibilityNodeInfo root) {
        var pending = new ArrayDeque<AccessibilityNodeInfo>();
        pending.add(root);
        int visited = 0;
        while (!pending.isEmpty() && visited++ < 240 && nodes.size() < 80) {
            var info = pending.remove();
            if (!info.isVisibleToUser() || hidden(info)) continue;
            var node = new Node(info);
            if (!node.label.isEmpty() || !node.description.isEmpty() || info.isClickable() || info.isEditable()) {
                var bounds = new Rect();
                info.getBoundsInScreen(bounds);
                elements.put(Api.object("node", nodes.size(), "text", node.label,
                        "description", node.description, "role", clipped(info.getClassName()),
                        "clickable", info.isClickable() && info.isEnabled(), "editable", info.isEditable(),
                        "bounds", new JSONArray(List.of(bounds.left, bounds.top, bounds.right, bounds.bottom))));
                nodes.add(node);
            }
            for (int index = 0; index < info.getChildCount() && pending.size() < 240; index++) {
                var child = info.getChild(index);
                if (child != null) pending.add(child);
            }
        }
    }

    static JSONObject apps(Context context, String query) {
        var matches = new JSONArray();
        var manager = context.getPackageManager();
        var filter = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> seen = new HashSet<>();
        for (var action : manager.queryIntentActivities(filter, 0)) {
            var name = action.activityInfo.packageName;
            var label = clipped(action.loadLabel(manager));
            if (!name.toLowerCase(Locale.ROOT).contains(query) && !label.toLowerCase(Locale.ROOT).contains(query)) continue;
            if (seen.add(name)) matches.put(Api.object("package", name, "label", label));
            if (matches.length() == 200) break;
        }
        return Api.object("ok", true, "apps", matches);
    }

    static boolean open(Context context, String packageName) {
        PackageManager manager = context.getPackageManager();
        Intent launch = manager.getLaunchIntentForPackage(packageName);
        if (launch == null) return false;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(launch);
        return true;
    }

    static boolean hidden(AccessibilityNodeInfo info) {
        return info.isPassword() || (Build.VERSION.SDK_INT >= 34 && info.isAccessibilityDataSensitive());
    }

    private static String clipped(CharSequence value) {
        return value == null ? "" : value.subSequence(0, Math.min(value.length(), 180)).toString();
    }
}
