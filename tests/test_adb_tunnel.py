import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import socket
import tempfile
import threading
import time
import unittest

from adb_tunnel import AdbTunnel
from relay import Relay


class Client:
    def __init__(self, relay, token):
        self.relay = relay
        self.token = token

    def request(self, path, body=None):
        status, result = self.relay.dispatch(path, self.token, body or {})
        if status != 200:
            raise ValueError(result["error"])
        return result


class AdbTunnelTest(unittest.TestCase):
    def test_tunnel_roundtrip_with_split_frames_and_revocation(self):
        with tempfile.TemporaryDirectory() as root, ThreadPoolExecutor() as peers:
            state = Path(root) / "device.state"
            state.write_text(hashlib.sha256(b"phone").hexdigest())
            relay = Relay("operator", state)
            phone = Client(relay, "phone")
            operator = Client(relay, "operator")
            pair = {"listener": "test-phone"}
            request_bytes = os.urandom(180_000)
            reply_bytes = os.urandom(97_000)
            finished = threading.Event()

            def adbd():
                job = phone.request("/phone/listen", pair)["job"]
                self.assertEqual(job["op"], "adb_open")
                wire = {**pair, "channel": job["channel"]}
                response = phone.request("/phone/result", {**pair, "id": job["id"], "result": {"ok": True}})
                self.assertEqual(response, {"received": True})
                received = bytearray()
                while len(received) < len(request_bytes):
                    data = phone.request("/phone/adb/read", wire)
                    received.extend(base64.b64decode(data["data"]))
                self.assertEqual(received, request_bytes)
                with self.assertRaisesRegex(ValueError, "adb_wrong_phone_listener"):
                    phone.request("/phone/adb/read", {**wire, "listener": "other"})
                for start in range(0, len(reply_bytes), 32768):
                    chunk = base64.b64encode(reply_bytes[start:start + 32768]).decode()
                    phone.request("/phone/adb/write", {**wire, "data": chunk})
                phone.request("/phone/adb/finish", wire)
                finished.wait(3)
                return wire

            peer = peers.submit(adbd)
            for _ in range(100):
                if operator.request("/operator/status")["authorized"]:
                    break
                time.sleep(0.01)
            with AdbTunnel(operator) as local:
                host, port = local.address.split(":")
                with socket.create_connection((host, int(port)), timeout=4) as client:
                    client.sendall(request_bytes)
                    received = bytearray()
                    while chunk := client.recv(32768):
                        received.extend(chunk)
                    self.assertEqual(received, reply_bytes)
                finished.set()
                wire = peer.result(3)
                phone.request("/phone/unlisten", pair)
                with self.assertRaisesRegex(ValueError, "adb_stream_closed"):
                    operator.request("/operator/adb/write", {"channel": wire["channel"], "data": "YWJj"})

    def test_adb_requires_the_phone_to_be_listening(self):
        with tempfile.TemporaryDirectory() as root:
            relay = Relay("operator", Path(root) / "device.state")
            self.assertEqual(relay.dispatch("/operator/adb/open", "wrong", {})[0], 401)
            self.assertEqual(relay.dispatch("/operator/adb/open", "operator", {})[0], 409)
            self.assertEqual(relay.dispatch("/operator/action", "operator", {"op": "adb_open"})[0], 400)
