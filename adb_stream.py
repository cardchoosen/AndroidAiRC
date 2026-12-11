"""A single bounded duplex stream held by the authenticated relay."""
import base64
from collections import deque
import secrets
import time

CHUNK = 32 * 1024
BUFFER = 8
WAIT = 15
IDLE_TIMEOUT = 40


class AdbStream:
    def __init__(self, condition, listener):
        self.id = secrets.token_urlsafe(24)
        self.listener = listener
        self.condition = condition
        self.queues = {"phone": deque(), "operator": deque()}
        self.ended = set()
        now = time.monotonic()
        self.seen = {"phone": now, "operator": now}
        self.closed = False

    def alive(self, now):
        return not self.closed and now - min(self.seen.values()) < IDLE_TIMEOUT

    def abort(self):
        self.closed = True
        for queue in self.queues.values():
            queue.clear()
        self.condition.notify_all()

    def exchange(self, side, operation, data):
        self.seen[side] = time.monotonic()
        peer = "phone" if side == "operator" else "operator"
        if operation == "close":
            self.abort()
        if self.closed:
            return 200, {"closed": True}
        if operation == "finish":
            self.ended.add(side)
            self.condition.notify_all()
            return 200, {}
        if operation == "read":
            queue = self.queues[peer]
            self.condition.wait_for(lambda: self.closed or peer in self.ended or queue, timeout=WAIT)
            if queue:
                chunk = queue.popleft()
                self.condition.notify_all()
                return 200, {"data": chunk}
            return 200, {"closed": True} if self.closed or peer in self.ended else {}
        if operation != "write":
            return 404, {"error": "unknown_adb_operation"}

        chunk = data.get("data")
        if not isinstance(chunk, str) or not 1 <= len(chunk) <= (CHUNK + 2) // 3 * 4:
            return 400, {"error": "invalid_adb_chunk"}
        try:
            if not 1 <= len(base64.b64decode(chunk, validate=True)) <= CHUNK:
                raise ValueError
        except ValueError:
            return 400, {"error": "invalid_adb_chunk"}
        queue = self.queues[side]
        self.condition.wait_for(lambda: self.closed or side in self.ended or len(queue) < BUFFER, timeout=WAIT)
        if self.closed or side in self.ended:
            return 200, {"closed": True}
        if len(queue) == BUFFER:
            return 504, {"error": "adb_backpressure"}
        queue.append(chunk)
        self.condition.notify_all()
        return 200, {}
