import hashlib
from http.server import ThreadingHTTPServer
from pathlib import Path
import tempfile
from threading import Thread
import time
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from zipfile import ZipFile

from controller import Client, definitions, root_action, root_install_apk
from relay import Handler, Relay


class RootApkTest(unittest.TestCase):
    def test_upload_is_authenticated_and_download_is_bound_to_current_job(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            state = folder / "device.state"
            phone_token = "phone-token"
            operator_token = "operator-token" * 3
            state.write_text(hashlib.sha256(phone_token.encode()).hexdigest())
            apk = folder / "test.apk"
            with ZipFile(apk, "w") as archive:
                archive.writestr("AndroidManifest.xml", b"test APK fixture")
            with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as http:
                http.relay = Relay(operator_token, state)
                thread = Thread(target=http.serve_forever, daemon=True)
                thread.start()
                origin = f"http://127.0.0.1:{http.server_port}"
                client = Client("https://example.test", operator_token)
                client.url = origin
                errors = []

                def phone():
                    body = {"listener": "phone-listener"}
                    def poll(op):
                        code, response = http.relay.dispatch("/phone/listen", phone_token, body)
                        self.assertEqual(code, 200)
                        self.assertEqual(response["job"]["op"], op)
                        return response["job"]
                    def complete(job, result):
                        code, _ = http.relay.dispatch("/phone/result", phone_token, {
                            **body, "id": job["id"], "result": result,
                        })
                        self.assertEqual(code, 200)
                    try:
                        complete(poll("root_status"), {"ok": True, "enabled": True, "available": True})
                        job = poll("root_install")
                        path = origin + "/phone/root/apk/" + job["artifact"]
                        with self.assertRaises(HTTPError) as unauthorized:
                            urlopen(path, timeout=3)
                        self.assertEqual(unauthorized.exception.code, 404)
                        paired = Request(path, headers={"Authorization": "Bearer " + phone_token})
                        with urlopen(paired, timeout=3) as response:
                            data = response.read()
                        self.assertEqual(data, apk.read_bytes())
                        self.assertEqual(job["sha256"], hashlib.sha256(data).hexdigest())
                        complete(job, {"ok": True, "output": "Success"})
                    except Exception as error:
                        errors.append(error)

                try:
                    outsider = Request(origin + "/operator/root/upload", data=b"test")
                    with self.assertRaises(HTTPError) as invalid_upload:
                        urlopen(outsider, timeout=3)
                    self.assertEqual(invalid_upload.exception.code, 401)
                    phone_thread = Thread(target=phone, daemon=True)
                    phone_thread.start()
                    for _ in range(100):
                        if client.request("/operator/status")["authorized"]:
                            break
                        time.sleep(.01)
                    result = root_install_apk(client, str(apk))
                    self.assertEqual(result["apk"], "test.apk")
                    phone_thread.join(3)
                    self.assertFalse(errors)
                    self.assertIsNone(http.relay.root_apk)
                finally:
                    http.shutdown()

    def test_root_action_requires_package_or_volume_when_applicable(self):
        class NoRequest:
            def request(self, *args):
                raise AssertionError("invalid command must not be sent")
        for value in [{"action": "uninstall"}, {"action": "media_volume", "value": True}, {"action": "shell"}]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                root_action(NoRequest(), value)
        definition = next(tool for tool in definitions() if tool["name"] == "phone_root_action")
        self.assertEqual(definition["inputSchema"]["required"], ["action"])
