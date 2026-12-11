import hashlib
from pathlib import Path
import tempfile
import threading
import time
import unittest

from unittest.mock import patch

from controller import definitions, tool_call
from relay import Relay


class RelayTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.state = Path(self.directory.name) / "device.state"
        self.apk = Path(self.directory.name) / "test.apk"
        self.apk.write_bytes(b"apk")
        self.relay = Relay("operator", self.state, self.apk)

    def pair(self):
        _, pairing = self.relay.dispatch("/operator/pair", "operator", {})
        result = self.relay.dispatch("/pair", "", pairing)
        self.assertEqual(result[0], 200)
        return result[1]["token"]

    def test_pair_and_session(self):
        self.assertEqual(self.relay.dispatch("/operator/status", "bad", {})[0], 401)
        token = self.pair()
        self.assertEqual(self.state.read_text(), hashlib.sha256(token.encode()).hexdigest())
        self.assertEqual(self.state.stat().st_mode & 0o777, 0o600)
        body = {"op": "observe"}
        self.assertEqual(self.relay.dispatch("/operator/action", "operator", body)[0], 409)
        self.assertEqual(self.relay.dispatch("/phone/start", token, {})[0], 200)
        results = []
        thread = threading.Thread(target=lambda: results.append(
            self.relay.dispatch("/operator/action", "operator", body)))
        thread.start()
        for _ in range(100):
            _, response = self.relay.dispatch("/phone/poll", token, {})
            if "job" in response:
                break
            time.sleep(0.01)
        self.assertNotIn("job", self.relay.dispatch("/phone/poll", token, {})[1])
        result = {"id": response["job"]["id"], "result": {"ok": True, "image": "sample"}}
        self.assertEqual(self.relay.dispatch("/phone/result", "bad", result)[0], 401)
        self.assertEqual(self.relay.dispatch("/phone/result", token, result)[0], 200)
        thread.join(2)
        self.assertEqual(results, [(200, result["result"])])
        self.assertEqual(self.relay.dispatch("/phone/stop", token, {})[0], 200)
        self.assertEqual(self.relay.dispatch("/operator/action", "operator", body)[0], 409)

    def test_phone_can_release_pairing_and_pair_again(self):
        old = self.pair()
        self.assertEqual(self.relay.dispatch("/phone/pairing-status", old, {}), (200, {"paired": True}))
        self.assertFalse(self.relay.dispatch("/operator/status", "operator", {})[1]["authorized"])
        self.assertEqual(self.relay.dispatch("/phone/unpair", "bad", {})[0], 401)
        self.relay.dispatch("/phone/start", old, {})
        self.assertTrue(self.relay.dispatch("/operator/status", "operator", {})[1]["authorized"])
        self.assertEqual(self.relay.dispatch("/phone/unpair", old, {}), (200, {"paired": False}))
        self.assertFalse(self.state.exists())
        status = self.relay.dispatch("/operator/status", "operator", {})[1]
        self.assertFalse(status["paired"])
        self.assertFalse(status["authorized"])
        new = self.pair()
        self.assertNotEqual(old, new)
        self.assertEqual(self.relay.dispatch("/phone/pairing-status", old, {})[0], 401)
        self.assertEqual(self.relay.dispatch("/phone/pairing-status", new, {})[0], 200)

    def test_revoke_and_temporary_download(self):
        token = self.pair()
        code, apk = self.relay.dispatch("/operator/apk", "operator", {})
        self.assertEqual(code, 200)
        with self.relay.open_apk(apk["path"]) as stream:
            self.assertEqual(stream.read(), b"apk")
        self.relay.dispatch("/operator/apk", "operator", {})
        self.assertIsNone(self.relay.open_apk(apk["path"]))
        self.assertEqual(self.relay.dispatch("/operator/revoke", "operator", {})[0], 200)
        self.assertFalse(self.state.exists())
        self.assertEqual(self.relay.dispatch("/phone/start", token, {})[0], 401)

    def test_standing_access_survives_disconnect_and_stops_from_phone(self):
        token = self.pair()
        listener = {"listener": "standing-session"}
        observed = []
        waiting = threading.Thread(target=lambda: observed.append(
            self.relay.dispatch("/phone/listen", token, listener)), daemon=True)
        with patch("relay.LISTEN_SECONDS", 0.5):
            waiting.start()
            for _ in range(100):
                _, status = self.relay.dispatch("/operator/status", "operator", {})
                if status["standing_access"]:
                    break
                time.sleep(0.002)
            self.assertTrue(status["authorized"])
            status_code, _ = self.relay.dispatch("/operator/action", "operator", {"op": "disconnect"})
            self.assertEqual(status_code, 200)
            self.assertTrue(self.relay.dispatch("/operator/status", "operator", {})[1]["authorized"])
            results = []
            operator = threading.Thread(target=lambda: results.append(
                self.relay.dispatch("/operator/action", "operator", {"op": "observe"})), daemon=True)
            operator.start()
            waiting.join(1)
            code, response = observed[0]
            self.assertEqual(code, 200)
            job = response["job"]
            self.assertEqual(job["op"], "observe")
            result = {"id": job["id"], "result": {"ok": True}}
            self.assertEqual(self.relay.dispatch("/phone/result", token, result)[0], 409)
            self.assertEqual(self.relay.dispatch("/phone/result", token, {**listener, **result})[0], 200)
            operator.join(1)
            self.assertEqual(results, [(200, {"ok": True})])
            self.relay.dispatch("/phone/unlisten", token, listener)
            self.assertFalse(self.relay.dispatch("/operator/status", "operator", {})[1]["authorized"])
            self.assertEqual(self.relay.dispatch("/phone/listen", token, listener)[0], 409)

    def test_mcp_image_is_image_content(self):
        class Client:
            def request(self, path, data):
                return {"ok": True, "observation": "123", "image": "anBlZw=="}
        response = tool_call(Client(), "phone_observe", {})
        self.assertEqual(response["content"][1]["mimeType"], "image/jpeg")
        self.assertNotIn("image", response["content"][0]["text"])
        self.assertIn("phone_tap", {tool["name"] for tool in definitions()})
