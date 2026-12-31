"""Bounded transfers for mobile connections that drop during a larger response."""

from __future__ import annotations

import asyncio
import gzip
import hashlib
import hmac
import logging
import os
import re
import secrets
import stat
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from pathlib import Path

from aiohttp import web

from .chat_files import FILE_ID
from .jobs import MAX_FILE
from .lang import tr
from .library import Problem
from .pairing import digest

BLOCK = 11 * 1024
BLOCK_HEADER = "X-Droid-Block"
BLOCKS = (BLOCK, 64 * 1024, 256 * 1024)
# An escaped supplementary Unicode character may occupy 12 JSON bytes.
MAX_JSON = 1024 * 1024
MAX_VOICE = 12 * 1024 * 1024
LIMITS = {"upload": MAX_FILE, "voice": MAX_VOICE, "json": MAX_JSON}
DEVICE = web.RequestKey("device", str) if hasattr(web, "RequestKey") else "device"
PACKET = web.RequestKey("packed", bytes) if hasattr(web, "RequestKey") else "packed"
MOBILE = "X-Droid-Mobile"
ID = "X-Droid-Id"
OFFSET = "X-Droid-Offset"
TOTAL = "X-Droid-Total"
ENCODING = "X-Droid-Encoding"
HEADER = {"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}


@dataclass
class Upload:
    owner: str
    kind: str
    path: Path
    expires: float
    block: int = BLOCK
    parts: dict[int, int] = field(default_factory=dict)


def mobile(req):
    return req.headers.get(MOBILE) == "1"


def negotiated(req):
    proposed = req.headers.get(BLOCK_HEADER)
    return next((n for n in BLOCKS if str(n) == proposed), BLOCK)


def offset(value, maximum, block=BLOCK):
    if type(value) is not int or value < 0 or value >= maximum or value % block:
        raise Problem(tr("Некорректная позиция в файле.", "Invalid file offset."))
    return value


def checksum(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


class Transfers:
    """Short lived parts, scoped to one device. Never accept a client filesystem path."""

    def __init__(self, root: Path) -> None:
        self.root = root / "transfers"
        self.root.mkdir(mode=0o700, exist_ok=True)
        if not stat.S_ISDIR(self.root.lstat().st_mode):
            raise ValueError("The transfers directory must be a local directory.")
        for file in self.root.glob("*.part"):
            if not FILE_ID.fullmatch(file.stem):
                continue
            try:
                info = file.lstat()
                if stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
                    file.unlink()
            except FileNotFoundError:
                pass
        self.writes: dict[str, Upload] = {}
        self.reads: OrderedDict[str, tuple[str, float, bytes, int]] = OrderedDict()

    def expire(self, close: bool = False) -> None:
        now = time.monotonic()
        for key, entry in tuple(self.writes.items()):
            if close or entry.expires <= now:
                try:
                    entry.path.unlink(missing_ok=True)
                except OSError as exc:
                    # Keep expired entries inaccessible and retry at the next sweep or startup.
                    logging.warning("Could not remove partial transfer (%s)", type(exc).__name__)
                    continue
                self.writes.pop(key)
        for key, (_, expires, _, _) in tuple(self.reads.items()):
            if close or expires <= now:
                self.reads.pop(key)

    def start(self, device, kind, block=BLOCK):
        self.expire()
        if not isinstance(kind, str) or kind not in LIMITS:
            raise Problem(tr("Неверный тип файла.", "Invalid file type."))
        if len(self.writes) >= 16:
            raise Problem(
                tr(
                    "Слишком много незавершённых передач. Повторите позже.",
                    "Too many unfinished transfers. Try again later.",
                ),
                429,
            )
        key = secrets.token_hex(16)
        tmp = self.root / (key + ".part")
        tmp.touch(mode=0o600, exist_ok=False)
        self.writes[key] = Upload(digest(device), kind, tmp, time.monotonic() + 300, block)
        return dict(id=key, block=block)

    def entry(self, key, device):
        if not isinstance(key, str):
            raise Problem(tr("Нет номера передачи.", "Missing transfer ID."))
        entry = self.writes.get(key)
        if not entry or entry.expires <= time.monotonic() or entry.owner != digest(device):
            raise Problem(
                tr(
                    "Передача прервалась. Прикрепите файл ещё раз.",
                    "Transfer interrupted. Reattach the file.",
                ),
                409,
            )
        return entry

    def abort(self, device, key):
        entry = self.entry(key, device)
        entry.path.unlink(missing_ok=True)
        self.writes.pop(key)
        return dict(ok=True)

    def write(self, device, key, start, body):
        entry = self.entry(key, device)
        limit = LIMITS[entry.kind]
        offset(start, limit, entry.block)
        if not 0 < len(body) <= entry.block or start + len(body) > limit:
            raise Problem(tr("Файл слишком большой.", "File too large."), 413)
        # Repeated parts can safely replace the same range. Verify the whole file at commit.
        with entry.path.open("r+b", buffering=0) as f:
            if os.pwrite(f.fileno(), body, start) != len(body):
                raise Problem(tr("Не удалось сохранить часть файла.", "Could not save a chunk."), 503)
        entry.parts[start] = len(body)
        entry.expires = time.monotonic() + 300
        return dict(ok=True)

    async def finish(self, device, data, *, json_only):
        key = data.get("id")
        entry = self.entry(key, device)
        if (entry.kind == "json") != json_only:
            raise Problem(tr("Проверьте тип передачи.", "Check the transfer type."))
        n, sha = data.get("size"), data.get("sha256")
        if (
            type(n) is not int
            or not (0 < n <= LIMITS[entry.kind])
            or not isinstance(sha, str)
            or not re.fullmatch(r"[a-f0-9]{64}", sha)
        ):
            raise Problem(tr("Неверные сведения о файле.", "Invalid file metadata."))
        if entry.path.stat().st_size != n or any(
            entry.parts.get(i) != min(entry.block, n - i) for i in range(0, n, entry.block)
        ):
            raise Problem(tr("Получены не все части файла.", "Some chunks were not received."), 409)
        # After this point no more requests can modify a verified upload.
        self.writes.pop(key)
        try:
            if not hmac.compare_digest(await asyncio.to_thread(checksum, entry.path), sha):
                raise Problem(
                    tr(
                        "Файл передан не полностью. Выберите его заново.",
                        "File incomplete. Select it again.",
                    ),
                    409,
                )
            return entry
        except BaseException:
            entry.path.unlink(missing_ok=True)
            raise

    async def pack(self, req, response):
        if not mobile(req) or not isinstance(response, web.Response) or response.status != 200:
            return response
        raw = response.body
        if (
            response.content_type != "application/json"
            or not isinstance(raw, (bytes, bytearray))
            or len(raw) < 1024
        ):
            return response
        data = gzip.compress(raw, 3) if len(raw) < 80000 else await asyncio.to_thread(gzip.compress, raw, 3)
        block = negotiated(req)
        headers = {**HEADER, ENCODING: "gzip", TOTAL: str(len(data)), BLOCK_HEADER: str(block)}
        if len(data) > block:
            self.expire()
            key = secrets.token_hex(16)
            headers[ID] = key
            self.reads[key] = (digest(req[DEVICE]), time.monotonic() + 180, data, block)
            while len(self.reads) > 24 or sum(len(row[2]) for row in self.reads.values()) > 12 * 1024**2:
                self.reads.popitem(last=False)
        return web.Response(body=data[:block], content_type="application/octet-stream", headers=headers)

    def packet(self, device, args):
        info = self.reads.get(args.get("id"))
        if not info or info[0] != digest(device) or info[1] <= time.monotonic():
            raise Problem(tr("Ответ устарел. Обновите экран.", "Reply expired. Refresh the screen."), 409)
        data, block = info[2], info[3]
        start = offset(args.get("offset"), len(data), block)
        return web.Response(
            body=data[start : start + block],
            content_type="application/octet-stream",
            headers={**HEADER, OFFSET: str(start), TOTAL: str(len(data)), BLOCK_HEADER: str(block)},
        )
