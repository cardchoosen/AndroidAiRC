"""Expose one authenticated remote ADB stream on Mac loopback."""
import base64
from contextlib import suppress
import socket
import threading


class AdbTunnel:
    def __init__(self, client, port=0):
        self.client = client
        self.server = socket.socket()
        self.server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.server.bind(("127.0.0.1", port))
        self.server.listen(1)
        self.server.settimeout(0.5)
        self.address = "127.0.0.1:" + str(self.server.getsockname()[1])
        self.stopped = threading.Event()
        self.connection = None
        self.failure = None
        self.worker = threading.Thread(target=self.serve, daemon=True)

    def __enter__(self):
        self.worker.start()
        return self

    def __exit__(self, *error):
        self.stopped.set()
        if self.connection:
            with suppress(OSError):
                self.connection.shutdown(socket.SHUT_RDWR)
        self.server.close()
        self.worker.join(timeout=3)

    def serve(self):
        try:
            while not self.stopped.is_set():
                try:
                    connection, _ = self.server.accept()
                except socket.timeout:
                    continue
                with connection:
                    self.connection = connection
                    self.bridge(connection)
                self.connection = None
        except (OSError, ValueError) as error:
            if not self.stopped.is_set():
                self.failure = str(error)
                self.stopped.set()

    def bridge(self, connection):
        channel = self.client.request("/operator/adb/open")["channel"]
        ended = threading.Event()

        def exchange(action, data=None):
            body = {"channel": channel}
            if data is not None:
                body["data"] = base64.b64encode(data).decode("ascii")
            return self.client.request("/operator/adb/" + action, body)

        def pull():
            try:
                while not self.stopped.is_set() and not ended.is_set():
                    result = exchange("read")
                    if result.get("closed"):
                        connection.shutdown(socket.SHUT_WR)
                        return
                    if "data" in result:
                        connection.sendall(base64.b64decode(result["data"], validate=True))
            except (OSError, ValueError):
                with suppress(OSError):
                    connection.shutdown(socket.SHUT_RDWR)

        reader = threading.Thread(target=pull, daemon=True)
        reader.start()
        try:
            while not self.stopped.is_set():
                block = connection.recv(32 * 1024)
                if not block:
                    if not self.stopped.is_set():
                        exchange("finish")
                        reader.join(timeout=16)
                    break
                if exchange("write", block).get("closed"):
                    break
        finally:
            ended.set()
            with suppress(OSError, ValueError):
                exchange("close")
            with suppress(OSError):
                connection.shutdown(socket.SHUT_RDWR)
            reader.join(timeout=2)
