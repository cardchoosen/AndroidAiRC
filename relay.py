"""Single-owner relay. Run behind a trusted HTTPS reverse proxy."""
import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import threading
import time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from adb_stream import AdbStream
from root_apk import MAX_APK, RootApk

MAX_BODY = 5 * 1024 * 1024
SESSION_SECONDS = 900  # Compatibility with AndroidAiRC 0.1.
LISTEN_SECONDS = 45
PRESENCE_SECONDS = 60
OPERATIONS = {"observe", "tap", "swipe", "back", "text", "disconnect",
              "home", "ui", "apps", "open_app", "tap_node", "long_press", "root_status", "root_action"}


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


class Relay:
    def __init__(self, operator, state_path, apk=None):
        self.operator = operator
        self.state_path = Path(state_path)
        self.phone = self.state_path.read_text().strip() if self.state_path.exists() else ""
        self.lock = threading.Condition()
        self.pairing = None
        self.expires = self.seen = 0
        self.pending = None
        self.listener = None
        self.listener_seen = 0
        self.retired_listeners = deque(maxlen=32)
        self.adb = None
        self.attempts = deque()
        self.allowed = False
        self.apk = Path(apk) if apk else None
        self.download = None
        self.root_apk = None
        self.uploading = False

    def open_apk(self, path):
        with self.lock:
            if (self.download and time.monotonic() < self.download[1]
                    and hmac.compare_digest(digest(path), self.download[0])):
                return self.apk.open("rb")
        return None

    def dispatch(self, path, bearer, body):
        with self.lock:
            now = time.monotonic()
            if self.root_apk and now >= self.root_apk.expires and self.pending is None:
                self.drop_root_apk()
            if path == "/pair":
                while self.attempts and now - self.attempts[0] > 60:
                    self.attempts.popleft()
                if len(self.attempts) >= 12:
                    return 429, {"error": "pairing_rate_limited"}
                self.attempts.append(now)
                candidate = body.get("code")
                if not isinstance(candidate, str) or not self.pairing or now >= self.pairing[1] or not hmac.compare_digest(digest(candidate), self.pairing[0]):
                    return 403, {"error": "pairing_code_invalid"}
                if self.phone:
                    return 409, {"error": "device_already_paired"}
                token = secrets.token_urlsafe(32)
                record = digest(token)
                temp = self.state_path.with_suffix(".tmp")
                fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "w") as stream:
                    stream.write(record)
                temp.replace(self.state_path)
                self.phone = record
                self.pairing = None
                return 200, {"token": token}

            if path.startswith("/phone/"):
                if not bearer or not hmac.compare_digest(digest(bearer), self.phone):
                    return 401, {"error": "phone_unauthorized"}
                if path == "/phone/pairing-status":
                    return 200, {"paired": True}
                if path == "/phone/unpair":
                    self.revoke_phone()
                    return 200, {"paired": False}
                if path.startswith("/phone/adb/"):
                    return self.adb_exchange("phone", path.rsplit("/", 1)[1], body)
                if path in {"/phone/listen", "/phone/unlisten"} or (path == "/phone/result" and "listener" in body):
                    return self.listener_call(path, body)
                return self.phone_call(path, body, now)

            if not bearer or not hmac.compare_digest(bearer.encode(), self.operator.encode()):
                return 401, {"error": "operator_unauthorized"}
            if path == "/operator/pair":
                if self.phone:
                    return 409, {"error": "device_already_paired"}
                code = secrets.token_urlsafe(18)
                self.pairing = (digest(code), now + 600)
                self.attempts.clear()
                return 200, {"code": code, "expires_in": 600}
            if path == "/operator/revoke":
                self.revoke_phone()
                return 200, {"revoked": True}
            if path == "/operator/apk":
                if not self.apk or not self.apk.is_file():
                    return 404, {"error": "apk_unavailable"}
                location = "/apk/" + secrets.token_urlsafe(24) + "/AndroidAiRC.apk"
                self.download = digest(location), now + 600
                return 200, {"path": location, "expires_in": 600}
            if path == "/operator/status":
                standing = self.listener_online(now)
                return 200, {"paired": bool(self.phone), "online": standing or now - self.seen < 8,
                             "authorized": standing or (self.allowed and now < self.expires and now - self.seen < 8),
                             "standing_access": standing}
            if path == "/operator/root/install":
                return self.root_install(body, now)
            if path == "/operator/adb/open":
                return self.adb_open(now)
            if path.startswith("/operator/adb/"):
                return self.adb_exchange("operator", path.rsplit("/", 1)[1], body)
            if path == "/operator/action":
                return self.action(body, now)
            return 404, {"error": "unknown_endpoint"}

    def revoke_phone(self):
        self.state_path.unlink(missing_ok=True)
        self.phone = ""
        self.pairing = None
        self.allowed = False
        self.expires = self.seen = 0
        self.listener = None
        self.listener_seen = 0
        self.retired_listeners.clear()
        self.close_adb()
        self.drop_root_apk()
        self.lock.notify_all()

    def drop_root_apk(self):
        if self.root_apk:
            self.root_apk.close()
            self.root_apk = None

    def upload_root_apk(self, source, size, bearer):
        if not bearer or not hmac.compare_digest(bearer.encode(), self.operator.encode()):
            return 401, {"error": "operator_unauthorized"}
        if not 1 <= size <= MAX_APK:
            return 413, {"error": "apk_size_out_of_range"}
        with self.lock:
            now = time.monotonic()
            if not self.listener_online(now):
                return 409, {"error": "phone_standing_access_required"}
            if self.uploading:
                return 409, {"error": "apk_upload_in_progress"}
            if self.root_apk and now < self.root_apk.expires:
                return 409, {"error": "apk_already_staged"}
            self.drop_root_apk()
            self.uploading = True
            listener = self.listener
        artifact = None
        try:
            artifact = RootApk(source, size, self.state_path.parent)
            with self.lock:
                if listener != self.listener or not self.listener_online(time.monotonic()):
                    artifact.close()
                    return 409, {"error": "phone_standing_access_required"}
                self.root_apk = artifact
                return 200, artifact.metadata()
        except (OSError, ValueError):
            return 400, {"error": "apk_upload_incomplete"}
        finally:
            with self.lock:
                self.uploading = False

    def root_install(self, body, now):
        if not self.listener_online(now):
            return 409, {"error": "phone_standing_access_required"}
        artifact = self.root_apk
        if not artifact or now >= artifact.expires or artifact.id != body.get("artifact"):
            return 404, {"error": "apk_not_staged"}
        if self.pending:
            return 409, {"error": "command_in_progress"}
        try:
            return self.action({"op": "root_install", **artifact.metadata()}, now, internal=True)
        finally:
            if self.root_apk is artifact:
                self.drop_root_apk()

    def root_download(self, artifact_id, bearer):
        with self.lock:
            artifact = self.root_apk
            job = self.pending
            if (not bearer or not hmac.compare_digest(digest(bearer), self.phone)
                    or not artifact or artifact.id != artifact_id or not job or not job["sent"]
                    or job["listener"] != self.listener or job["body"].get("artifact") != artifact_id):
                return None
            return artifact.reader(), artifact.size

    def listener_online(self, now):
        return self.listener is not None and now - self.listener_seen < PRESENCE_SECONDS

    def listener_call(self, path, body):
        listener = body.get("listener")
        if not isinstance(listener, str) or not 1 <= len(listener) <= 64:
            return 400, {"error": "invalid_listener"}
        if path == "/phone/unlisten":
            if listener not in self.retired_listeners:
                self.retired_listeners.append(listener)
            if self.listener == listener:
                self.close_adb()
                self.listener = None
                self.listener_seen = 0
                self.lock.notify_all()
            return 200, {"stopped": True}
        if listener in self.retired_listeners:
            return 409, {"error": "listener_disabled"}

        if path == "/phone/listen":
            if self.listener != listener:
                self.close_adb()
                if self.listener:
                    self.retired_listeners.append(self.listener)
                self.listener = listener
                self.lock.notify_all()
            self.listener_seen = time.monotonic()

            def ready():
                job = self.pending
                return (self.listener != listener or
                        (job and job["listener"] == listener and not job["sent"]))

            self.lock.wait_for(ready, timeout=LISTEN_SECONDS)
            if self.listener != listener:
                return 409, {"error": "listener_disabled"}
            self.listener_seen = time.monotonic()
            job = self.pending
            if job and job["listener"] == listener and not job["sent"]:
                job["sent"] = True
                return 200, {"job": {"id": job["id"], **job["body"]}}
            return 200, {}

        job = self.pending
        result = body.get("result")
        if (self.listener == listener and job and job["listener"] == listener and job["sent"]
                and job["id"] == body.get("id") and isinstance(result, dict)):
            self.listener_seen = time.monotonic()
            job["result"] = result
            self.lock.notify_all()
            return 200, {"received": True}
        return 409, {"error": "expired_command"}

    def phone_call(self, path, body, now):
        self.seen = now
        if path == "/phone/start":
            self.expires = now + SESSION_SECONDS
            self.allowed = True
            return 200, {"expires_in": SESSION_SECONDS}
        if path == "/phone/stop":
            self.expires = 0
            self.allowed = False
            self.lock.notify_all()
            return 200, {"stopped": True}
        if path == "/phone/poll":
            job = self.pending
            if not self.allowed or now >= self.expires:
                return 200, {"active": False}
            if job and job["listener"] is None and not job["sent"]:
                job["sent"] = True
                return 200, {"active": True, "job": {"id": job["id"], **job["body"]}}
            return 200, {"active": True}
        if path == "/phone/result":
            job = self.pending
            result = body.get("result")
            if job and job["listener"] is None and job["sent"] and job["id"] == body.get("id") and isinstance(result, dict):
                job["result"] = result
                if job["body"]["op"] == "disconnect":
                    self.allowed = False
                self.lock.notify_all()
                return 200, {"received": True}
            return 409, {"error": "expired_command"}
        return 404, {"error": "unknown_endpoint"}

    def close_adb(self):
        if self.adb:
            self.adb.abort()
            self.adb = None

    def adb_open(self, now):
        if not self.listener_online(now):
            return 409, {"error": "phone_standing_access_required"}
        if self.adb and self.adb.alive(now):
            return 409, {"error": "adb_stream_in_use"}
        self.close_adb()
        stream = AdbStream(self.lock, self.listener)
        self.adb = stream
        status, result = self.action({"op": "adb_open", "channel": stream.id}, now, internal=True)
        if status != 200 or result.get("ok") is not True or self.adb is not stream or stream.closed:
            if self.adb is stream:
                self.close_adb()
            return status, result
        return 200, {"channel": stream.id}

    def adb_exchange(self, side, operation, body):
        stream = self.adb
        if not stream or stream.id != body.get("channel"):
            return 410, {"error": "adb_stream_closed"}
        if side == "phone" and stream.listener != body.get("listener"):
            return 403, {"error": "adb_wrong_phone_listener"}
        now = time.monotonic()
        if stream.listener != self.listener or not self.listener_online(now) or not stream.alive(now):
            self.close_adb()
            return 410, {"error": "adb_stream_closed"}
        response = stream.exchange(side, operation, body)
        if stream.closed and self.adb is stream:
            self.adb = None
        return response

    def action(self, body, now, internal=False):
        op = body.get("op")
        if not isinstance(op, str) or (op not in OPERATIONS and not (internal and op in {"adb_open", "root_install"})):
            return 400, {"error": "unknown_operation"}
        listener = self.listener if self.listener_online(now) else None
        if not listener and (not self.allowed or now >= self.expires or now - self.seen >= 8):
            return 409, {"error": "phone_must_start_assistance"}
        if self.pending:
            return 409, {"error": "command_in_progress"}
        if listener and op == "disconnect":
            return 200, {"ok": True, "standing_access": True}
        job = {"id": secrets.token_urlsafe(12), "body": body, "sent": False,
               "result": None, "listener": listener}
        self.pending = job
        self.lock.notify_all()
        try:
            self.lock.wait_for(lambda: job["result"] is not None
                               or (self.listener != listener if listener else not self.allowed),
                               timeout=215 if op == "root_install" else 12)
            if job["result"] is not None:
                return 200, job["result"]
            return 504, {"error": "command_unconfirmed"}
        finally:
            self.pending = None


class Handler(BaseHTTPRequestHandler):
    def bearer(self):
        authorization = self.headers.get("Authorization", "")
        return authorization.removeprefix("Bearer ") if authorization.startswith("Bearer ") else ""

    def do_POST(self):
        if self.path == "/operator/root/upload":
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self.reply(400, {"error": "invalid_content_length"})
                return
            self.connection.settimeout(20)
            status, result = self.server.relay.upload_root_apk(self.rfile, length, self.bearer())
            self.reply(status, result)
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > MAX_BODY:
                self.reply(413, {"error": "body_too_large"})
                return
            self.connection.settimeout(15)
            raw = self.rfile.read(length)
            body = json.loads(raw) if raw else {}
            if not isinstance(body, dict):
                raise ValueError("expected object")
        except (ValueError, UnicodeDecodeError, TimeoutError):
            self.reply(400, {"error": "invalid_json"})
            return
        status, result = self.server.relay.dispatch(self.path, self.bearer(), body)
        self.reply(status, result)

    def do_GET(self):
        if self.path.startswith("/phone/root/apk/"):
            private = self.server.relay.root_download(self.path.rsplit("/", 1)[1], self.bearer())
            if private is None:
                self.reply(404, {"error": "apk_not_available"})
                return
            descriptor, size = private
            try:
                self.connection.settimeout(20)
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.android.package-archive")
                self.send_header("Content-Length", str(size))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                offset = 0
                while offset < size:
                    block = os.pread(descriptor, min(128 * 1024, size - offset), offset)
                    if not block:
                        break
                    self.wfile.write(block)
                    offset += len(block)
            except (OSError, TimeoutError):
                pass
            finally:
                os.close(descriptor)
            return
        if self.path.startswith("/apk/"):
            stream = self.server.relay.open_apk(self.path)
            if stream is not None:
                import shutil
                with stream:
                    self.send_response(200)
                    self.send_header("Content-Type", "application/vnd.android.package-archive")
                    self.send_header("Content-Length", str(os.fstat(stream.fileno()).st_size))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    try:
                        shutil.copyfileobj(stream, self.wfile)
                    except (BrokenPipeError, ConnectionResetError):
                        pass
                return
        self.reply(200 if self.path == "/healthz" else 404,
                   {"ok": self.path == "/healthz"})

    def reply(self, status, result):
        data = json.dumps(result, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def log_message(self, format, *args):
        pass  # Requests can include screen content or credentials.


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8886)
    parser.add_argument("--state", default="device.state")
    parser.add_argument("--apk")
    args = parser.parse_args()
    token = os.environ.get("ANDROID_ASSIST_OPERATOR", "")
    if len(token) < 32 or not token.isascii():
        parser.error("ANDROID_ASSIST_OPERATOR must be a random ASCII token of at least 32 characters")
    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        server.relay = Relay(token, args.state, args.apk)
        server.serve_forever()


if __name__ == "__main__":
    main()
