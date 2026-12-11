package org.androidassist;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class Api {
    static final class Failure extends IOException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }
    static JSONObject object(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int index = 0; index < pairs.length; index += 2) {
                result.put((String) pairs[index], pairs[index + 1]);
            }
            return result;
        } catch (org.json.JSONException error) {
            throw new IllegalArgumentException(error);
        }
    }

    static String server(String address) {
        URI uri = URI.create(address.trim());
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getQuery() != null
                || uri.getFragment() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("请输入有效的 HTTPS 服务器地址");
        }
        return uri.toASCIIString().replaceAll("/+$", "");
    }

    static void downloadApk(String server, String token, JSONObject job, File file, BooleanSupplier allowed) throws Exception {
        String artifact = job.optString("artifact");
        String expected = job.optString("sha256");
        long size = job.optLong("size");
        if (!artifact.matches("[A-Za-z0-9_-]{32}") || !expected.matches("[0-9a-f]{64}")
                || size <= 0 || size > 128L * 1024 * 1024) throw new IOException("invalid_apk_metadata");
        var connection = (HttpsURLConnection) URI.create(server + "/phone/root/apk/" + artifact).toURL().openConnection();
        try {
            connection.setConnectTimeout(4500);
            connection.setReadTimeout(14000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() != size) {
                throw new IOException("apk_download_unavailable");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long received = 0;
            long end = android.os.SystemClock.elapsedRealtime() + 90000;
            try (var input = connection.getInputStream(); var output = new FileOutputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (!allowed.getAsBoolean()) throw new IOException("root_disabled_on_phone");
                    if (android.os.SystemClock.elapsedRealtime() > end) throw new IOException("apk_download_timed_out");
                    received += count;
                    if (received > size) throw new IOException("apk_size_mismatch");
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
            }
            var actual = new StringBuilder();
            for (byte octet : digest.digest()) actual.append(String.format(java.util.Locale.ROOT, "%02x", octet & 255));
            if (received != size || !expected.contentEquals(actual)) throw new IOException("apk_digest_mismatch");
        } finally {
            connection.disconnect();
        }
    }

    static JSONObject post(String server, String token, String path, JSONObject data) throws Exception {
        HttpsURLConnection connection = (HttpsURLConnection) URI.create(server + path).toURL().openConnection();
        boolean complete = false;
        try {
            connection.setConnectTimeout(4500);
            int timeout = "/phone/listen".equals(path) ? 52000 : path.startsWith("/phone/adb/") ? 20000 : 4500;
            connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            if (!token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
            byte[] request = data.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(request.length);
            try (var stream = connection.getOutputStream()) {
                stream.write(request);
            }
            int status = connection.getResponseCode();
            var response = status == 200 ? connection.getInputStream() : connection.getErrorStream();
            try (var stream = response) {
                if (stream == null) throw new IOException("HTTP " + status);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (bytes.size() + count > 65536) throw new IOException("服务器回复过大");
                    bytes.write(buffer, 0, count);
                }
                JSONObject result = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                complete = true;
                if (status != 200) throw new Failure(status, result.optString("error", "HTTP " + status));
                return result;
            }
        } finally {
            if (!complete) connection.disconnect();
        }
    }
}
