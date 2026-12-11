package org.androidassist;

import android.util.Base64;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

final class AdbBridge {
    private final String server;
    private final String token;
    private final String listener;
    private final String channel;
    private final Socket socket = new Socket();
    private final AtomicBoolean closed = new AtomicBoolean();
    private int openPumps = 2;

    AdbBridge(String server, String token, String listener, String channel, int port) throws IOException {
        this.server = server;
        this.token = token;
        this.listener = listener;
        this.channel = channel;
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        } catch (IOException failure) {
            socket.close();
            throw failure;
        }
    }

    void start() {
        new Thread(this::receive, "assist-adb-receive").start();
        new Thread(this::send, "assist-adb-send").start();
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        new Thread(() -> {
            try {
                exchange("close", null);
            } catch (Exception ignored) {
            }
        }, "assist-adb-close").start();
    }

    private JSONObject exchange(String action, String data) throws Exception {
        JSONObject body = Api.object("channel", channel, "listener", listener);
        if (data != null) body.put("data", data);
        return Api.post(server, token, "/phone/adb/" + action, body);
    }

    private void send() {
        byte[] chunk = new byte[32 * 1024];
        try {
            var input = socket.getInputStream();
            while (!closed.get()) {
                int length = input.read(chunk);
                if (length < 0) {
                    exchange("finish", null);
                    pumpEnded();
                    return;
                }
                String data = Base64.encodeToString(chunk, 0, length, Base64.NO_WRAP);
                if (exchange("write", data).optBoolean("closed")) break;
            }
        } catch (Exception ignored) {
        }
        close();
    }

    private void receive() {
        try {
            var output = socket.getOutputStream();
            while (!closed.get()) {
                JSONObject packet = exchange("read", null);
                if (packet.optBoolean("closed")) {
                    socket.shutdownOutput();
                    pumpEnded();
                    return;
                }
                if (packet.has("data")) output.write(Base64.decode(packet.getString("data"), Base64.NO_WRAP));
            }
        } catch (Exception ignored) {
        }
        close();
    }

    private synchronized void pumpEnded() {
        if (--openPumps == 0) close();
    }
}
