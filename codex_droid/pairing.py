"""Owner-only, one-use pairing for a single Android installation."""

import hashlib
import hmac
import re
import secrets
import sqlite3
import time
from contextlib import closing, contextmanager

from .storage import STATE

LIFETIME = 300
ATTEMPTS = 6


def digest(value):
    return hashlib.sha256(value.encode("ascii")).hexdigest()


class Pairing:
    def __init__(self, directory=STATE):
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.path = directory / "device.sqlite"
        self.path.touch(mode=0o600, exist_ok=True)
        with self.transaction() as con:
            con.execute("""CREATE TABLE IF NOT EXISTS pairing (
                id INTEGER PRIMARY KEY CHECK(id=1), code TEXT, expires INTEGER,
                attempts INTEGER, device TEXT, registered INTEGER)""")
            con.execute("INSERT OR IGNORE INTO pairing(id) VALUES(1)")

    @contextmanager
    def transaction(self):
        with closing(sqlite3.connect(self.path, timeout=4)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            yield db

    def paired(self):
        with self.transaction() as db:
            return db.execute("SELECT device IS NOT NULL FROM pairing").fetchone()[0] == 1

    def issue(self):
        code = f"{secrets.randbelow(10**10):010d}"
        with self.transaction() as db:
            db.execute(
                "UPDATE pairing SET code=?, expires=?, attempts=?",
                (digest(code), int(time.time()) + LIFETIME, ATTEMPTS),
            )
        return code

    def enroll(self, code, secret):
        if not (
            isinstance(secret, str)
            and re.fullmatch(r"[a-f0-9]{64}", secret)
            and isinstance(code, str)
            and re.fullmatch(r"[0-9]{10}", code)
        ):
            return False
        with self.transaction() as db:
            row = db.execute("SELECT code,expires,attempts FROM pairing").fetchone()
            if not row[0] or row[1] <= int(time.time()) or row[2] <= 0:
                return False
            if not hmac.compare_digest(row[0], digest(code)):
                db.execute("UPDATE pairing SET attempts=attempts-1")
                return False
            db.execute(
                "UPDATE pairing SET code=NULL,expires=0,attempts=0,device=?,registered=?",
                (digest(secret), int(time.time())),
            )
            return True

    def valid(self, secret):
        if not isinstance(secret, str) or not re.fullmatch(r"[a-f0-9]{64}", secret):
            return False
        with closing(sqlite3.connect(self.path, timeout=3)) as db:
            (device,) = db.execute("SELECT device FROM pairing").fetchone()
        return bool(device and hmac.compare_digest(device, digest(secret)))

    def revoke(self, secret=None):
        with self.transaction() as db:
            if secret is not None:
                (device,) = db.execute("SELECT device FROM pairing").fetchone()
                if not device or not hmac.compare_digest(device, digest(secret)):
                    return False
            db.execute("UPDATE pairing SET device=NULL, code=NULL, attempts=0, expires=0, registered=NULL")
            return True
