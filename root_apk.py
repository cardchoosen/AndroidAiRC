"""One ephemeral, verified APK for the paired device's root installer."""
import hashlib
import os
import secrets
import tempfile
import time

MAX_APK = 128 * 1024 * 1024


class RootApk:
    def __init__(self, source, size, folder):
        self.file = tempfile.TemporaryFile(dir=folder)
        self.size = size
        self.id = secrets.token_urlsafe(24)
        self.expires = time.monotonic() + 600
        checksum = hashlib.sha256()
        try:
            remaining = size
            while remaining:
                chunk = source.read(min(remaining, 128 * 1024))
                if not chunk:
                    raise ValueError("incomplete_apk_upload")
                self.file.write(chunk)
                checksum.update(chunk)
                remaining -= len(chunk)
            self.file.flush()
            self.sha256 = checksum.hexdigest()
        except Exception:
            self.close()
            raise

    def close(self):
        self.file.close()

    def reader(self):
        return os.dup(self.file.fileno())

    def metadata(self):
        return {"artifact": self.id, "size": self.size, "sha256": self.sha256}
