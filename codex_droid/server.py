"""Authenticated HTTPS service for one paired Android client."""

import asyncio
import base64
import contextlib
import hashlib
import json
import logging
import os
import secrets
import sqlite3
import subprocess
import sys
import threading
import time
from collections.abc import Callable
from pathlib import Path
from urllib.parse import unquote
from zipfile import BadZipFile, ZipFile

from aiohttp import web

from . import VERSION_CODE
from . import __version__ as VERSION_NAME
from .codex_adapter import RpcError
from .jobs import MAX_FILE, Jobs
from .lang import language, tr
from .library import Library, Problem, clean
from .pairing import STATE, Pairing
from .voice import transcribe
from .wire import (
    BLOCK_HEADER,
    DEVICE,
    HEADER,
    ID,
    MAX_JSON,
    MAX_VOICE,
    OFFSET,
    PACKET,
    TOTAL,
    Transfers,
    mobile,
    negotiated,
    offset,
)

APK = STATE / "update.apk"
SWEEP_INTERVAL = 30


def release_info(apk, channel="release"):
    """Read the version and checksum from a single, atomically published build."""
    try:
        with ZipFile(apk) as packaged:
            info = json.loads(packaged.read("res/raw/droid_release.json"))
        if (
            info["channel"] != channel
            or type(info["code"]) is not int
            or not isinstance(info["version"], str)
            or not info["version"]
        ):
            raise ValueError()
        apk.seek(0)
        return dict(
            code=info["code"],
            version=info["version"],
            size=os.fstat(apk.fileno()).st_size,
            sha256=hashlib.file_digest(apk, "sha256").hexdigest(),
        )
    except (OSError, KeyError, TypeError, ValueError, BadZipFile) as exc:
        raise Problem(
            tr("Не удалось проверить версию обновления.", "Could not check the update version."), 503
        ) from exc


def preview(stream, large):
    renderer = Path(__file__).parent / "preview.py"
    try:
        image = subprocess.run(
            [sys.executable, "-I", renderer, "large" if large else "small"],
            stdin=stream,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            check=True,
            timeout=9,
        ).stdout
        if not image or len(image) > 2_500_000:
            raise ValueError()
        return dict(jpeg=base64.b64encode(image).decode("ascii"))
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        raise Problem(
            tr(
                "Не удалось открыть изображение. Можно сохранить оригинал.",
                "Cannot preview this image. You can save the original.",
            ),
            422,
        ) from exc


def response(payload, status=200):
    body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
    res = web.Response(
        body=body,
        content_type="application/json",
        status=status,
        headers={"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"},
    )
    if len(body) > 1024:
        res.enable_compression()
    return res


async def json_body(req, *, limit=MAX_JSON):
    if req.content_type != "application/json" or req.content_length is None or req.content_length > limit:
        raise Problem(tr("Некорректный запрос.", "Invalid request."))
    async with asyncio.timeout(12):
        data = json.loads(req[PACKET]) if PACKET in req else await req.json()
    if not isinstance(data, dict):
        raise Problem(tr("Нужен объект запроса.", "Expected an object."))
    for key in ("chat", "folder", "model", "effort", "mode", "id", "cursor", "since", "question", "file"):
        if key in data and (not isinstance(data[key], str) or len(data[key]) > 220):
            raise Problem(tr("Проверьте параметры запроса.", "Invalid request parameters."))
    if "text" in data and not isinstance(data["text"], str):
        raise Problem(tr("Введите текст.", "Enter text."))
    return data


class Service:
    def __init__(self, root=STATE, library=None, *, test_apk=None):
        root.mkdir(parents=True, mode=0o700, exist_ok=True)
        self.pairing = Pairing(root)
        self._pairing_lock = asyncio.Lock()
        self.lib = library or Library(root)
        self.jobs = Jobs(self.lib)
        self.transfers = Transfers(root)
        self.speech = asyncio.Semaphore(1)
        self.previews = asyncio.Semaphore(2)
        self.io = asyncio.Semaphore(3)
        self.readers = asyncio.Semaphore(4)
        self.last_pruned = 0.0
        self.apk = test_apk or APK
        self.channel = "test" if test_apk else "release"
        self._release_key = self._release = None
        self._release_lock = threading.Lock()

    def _apk_info(self, file):
        # Ranges from the same atomically published file share a single verification.
        with self._release_lock:
            stat = os.fstat(file.fileno())
            key = (stat.st_dev, stat.st_ino, stat.st_ctime_ns, stat.st_mtime_ns, stat.st_size, self.channel)
            if self._release is None or self._release_key != key:
                self._release = release_info(file, self.channel)
                self._release_key = key
            return self._release.copy()

    def version(self):
        if not self.apk.is_file():
            return dict(version=VERSION_NAME, code=VERSION_CODE)
        with self.apk.open("rb") as file:
            return self._apk_info(file)

    async def _device_db(self, operation: Callable[..., bool], *args: object) -> bool:
        # Each operation opens its own SQLite connection. Keep the existing serial order
        # without freezing turns, sockets or timers while another process holds the DB.
        async with self._pairing_lock:
            try:
                return await asyncio.to_thread(operation, *args)
            except sqlite3.OperationalError as exc:
                logging.warning("Pairing storage unavailable (%s)", type(exc).__name__)
                raise Problem(
                    tr(
                        "ПК не смог проверить подключение. Повторите позже.",
                        "Could not check the device on the PC. Try again later.",
                    ),
                    503,
                ) from None

    @web.middleware
    async def guard(self, request, handler):
        language.set(
            "ru" if request.headers.get("Accept-Language", "ru").lower().startswith("ru") else "en"
        )
        try:
            # Range and JSON packing use our authenticated transfer protocol.
            # The Android client never needs compressed HTTP request bodies.
            if request.headers.get("Content-Encoding", "identity").lower() != "identity":
                raise Problem(tr("Некорректный запрос.", "Invalid request."), 415)
            if request.path != "/v1/pair":
                auth = request.headers.get("Authorization", "")
                if not auth.startswith("Bearer ") or not await self._device_db(
                    self.pairing.valid, auth[7:]
                ):
                    raise Problem(
                        tr("Создайте новый код на компьютере.", "Create a new code on the computer."), 401
                    )
                request[DEVICE] = auth[7:]
                if request.headers.get("X-Droid-Packed") == "1":
                    entry = await self.transfers.finish(
                        request[DEVICE], await json_body(request), json_only=True
                    )
                    try:
                        request[PACKET] = entry.path.read_bytes()
                    finally:
                        entry.path.unlink(missing_ok=True)
            res = await self.transfers.pack(request, await handler(request))
            if mobile(request):
                res.force_close()
            return res
        except Problem as ex:
            return response({"error": str(ex)}, ex.status)
        except (json.JSONDecodeError, UnicodeError, ValueError) as ex:
            return response(
                {
                    "error": clean(str(ex), 240)
                    if isinstance(ex, ValueError)
                    and not isinstance(ex, (json.JSONDecodeError, UnicodeError))
                    else tr("Некорректный запрос.", "Invalid request.")
                },
                400,
            )
        except RpcError as ex:
            return response({"error": clean(str(ex), 360)}, 409)
        except TimeoutError:
            return response(
                {"error": tr("ПК не успел ответить. Обновите экран.", "PC timed out. Refresh the screen.")},
                504,
            )
        except web.HTTPException as ex:
            return response({"error": tr("Действие недоступно.", "Action unavailable.")}, ex.status)
        except Exception as ex:
            logging.warning("Droid request error (%s)", type(ex).__name__)
            return response(
                {
                    "error": tr(
                        "Не удалось выполнить действие на ПК. Попробуйте ещё раз.",
                        "Could not complete the action on the PC. Try again.",
                    )
                },
                500,
            )

    async def pair(self, req):
        # This is the only endpoint open before authentication. It carries two short strings.
        data = await json_body(req, limit=1024)
        if not await self._device_db(self.pairing.enroll, data.get("code"), data.get("secret")):
            raise Problem(
                tr(
                    "Код не подошёл или истёк. На компьютере выполните codex-droid pair.",
                    "Invalid or expired code. Run codex-droid pair on the PC.",
                ),
                403,
            )
        logging.info("Android device paired")
        return response({"ok": True})

    async def command(self, req):
        op = req.match_info["op"]
        data = await json_body(req)
        tid, fid = data.get("chat", ""), data.get("folder", "")
        if op == "begin":
            result = self.transfers.start(req[DEVICE], data.get("kind"), negotiated(req))
        elif op == "abort":
            result = self.transfers.abort(req[DEVICE], data.get("id"))
        elif op == "packet":
            return self.transfers.packet(req[DEVICE], data)
        elif op == "finish":
            async with self.io:
                entry = await self.transfers.finish(req[DEVICE], data, json_only=False)
                try:
                    name = data.get("name")
                    if not isinstance(name, str) or not name or len(name) > 250:
                        raise Problem(tr("Некорректное имя файла.", "Invalid file name."))
                    result = await self.accept_file(req, entry.path, name, entry.kind == "voice")
                finally:
                    entry.path.unlink(missing_ok=True)
        elif op == "sync":
            result = await self.jobs.sync(data.get("since"), data.get("wait") is True)
        elif op in ("start", "start_full"):
            access = "full" if op == "start_full" else ""
            if data.get("access", "") != access:
                raise Problem(tr("Неизвестный режим доступа Codex.", "Unknown Codex access mode."))
            result = await self.jobs.start(data)
        elif op == "fork":
            result = await self.jobs.fork_draft(data.get("id"))
        elif op == "answer":
            result = self.jobs.answer(data)
        elif op == "stop":
            result = self.jobs.stop(data.get("id"))
        elif op == "steer":
            result = await self.jobs.steer(data)
        elif op == "job":
            result = self.jobs.details(data.get("id"))
            if not result:
                raise Problem(tr("Задача больше не найдена.", "Task not found."), 404)
        elif op == "unpair":
            await self._device_db(self.pairing.revoke, req[DEVICE])
            return response({"ok": True})
        elif op == "version":
            result = await asyncio.to_thread(self.version)
        elif op == "discard":
            self.jobs.remove_upload(data.get("id", ""))
            result = dict(ok=True)
        else:
            async with self.readers, asyncio.timeout(50):
                if op == "home":
                    activity: dict[str, int] = {}
                    for job in self.jobs.recent.values():
                        chat = job.get("chat")
                        if chat:
                            activity[chat] = max(
                                activity.get(chat, 0),
                                job["started"],
                                job.get("ended", 0) if job["state"] == "done" else 0,
                            )
                    result = await self.lib.home(data.get("force") is True, options=data, activity=activity)
                    if data.get("linkJobs") is True:
                        # The library may acquire the thread before the phone's next /sync.
                        # Read the bindings after home() and keep job contents out of the list.
                        visible = {row["id"] for row in result["chats"]}
                        result["jobChats"] = {
                            job["id"]: job["chat"]
                            for job in (*self.jobs.recent.values(), *self.jobs.live.values())
                            if job.get("chat") in visible
                        }
                    result["bridgeVersion"] = VERSION_NAME
                    if data.get("checkUpdate") is True:
                        with contextlib.suppress(Problem, OSError):
                            current = await asyncio.to_thread(self.version)
                            if current.get("sha256"):
                                result["update"] = current
                elif op == "thread":
                    result = await self.lib.history(tid, data.get("cursor", ""), data.get("force") is True)
                elif op == "preview":
                    await self.lib.chat(tid)
                    async with self.previews:
                        with self.attachment(tid, data) as (_, stream):
                            result = await asyncio.to_thread(preview, stream, data.get("large") is True)
                elif op == "settings":
                    result = await self.lib.settings(tid, fid)
                elif op == "live":
                    result = await self.lib.live(tid)
                elif op == "limits":
                    result = await self.lib.adapter.usage()
                elif op == "files":
                    await self.lib.chat(tid)
                    result = await asyncio.to_thread(self.lib.document_index, tid)
                else:
                    raise Problem(tr("Неизвестное действие.", "Unknown action."), 404)
        if not await self._device_db(self.pairing.valid, req[DEVICE]):
            raise Problem(tr("Доступ к устройству отключён.", "Access revoked."), 401)
        if op in ("home", "thread", "files", "preview"):
            return await asyncio.to_thread(response, result)
        return response(result)

    async def part(self, req):
        if req.content_length is None or not 0 < req.content_length <= negotiated(req):
            raise Problem(tr("Неверная длина части файла.", "Invalid chunk length."))
        try:
            start = int(req.headers.get(OFFSET, "-1"))
        except ValueError:
            raise Problem(tr("Некорректная позиция в файле.", "Invalid file offset.")) from None
        async with asyncio.timeout(25):
            body = await req.read()
        return response(self.transfers.write(req[DEVICE], req.headers.get(ID), start, body))

    async def accept_file(self, req, tmp, name, voice):
        if not await self._device_db(self.pairing.valid, req[DEVICE]):
            raise Problem(tr("Доступ отключён.", "Disconnected."), 401)
        if voice:
            async with self.speech, asyncio.timeout(155):
                try:
                    return dict(text=await transcribe(tmp))
                except RuntimeError as err:
                    raise Problem(str(err)) from err
        if time.monotonic() - self.last_pruned > 1800:
            self.jobs.prune()
            self.last_pruned = time.monotonic()
        (total,) = self.jobs.db.execute("SELECT COALESCE(SUM(size),0) FROM upload").fetchone()
        size = tmp.stat().st_size
        if total + size > 512 * 1024**2:
            raise Problem(
                tr(
                    "Хранилище черновиков заполнено. Удалите лишние вложения.",
                    "Too many unfinished uploads. Remove unused files.",
                ),
                413,
            )
        uid = secrets.token_hex(16)
        dest = self.jobs.inbox / uid
        tmp.replace(dest)
        try:
            self.jobs.uploaded(uid, name, size)
        except BaseException:
            dest.unlink(missing_ok=True)
            raise
        return dict(id=uid, size=size)

    async def upload(self, req):
        # A part is written directly to disk. Chunked uploads are also bounded.
        name = unquote(req.headers.get("X-File-Name", tr("файл", "file")))
        voice = req.path.endswith("/voice")
        limit = MAX_VOICE if voice else MAX_FILE
        if req.content_length and req.content_length > limit:
            raise Problem(tr("Файл слишком большой.", "File too large."), 413)
        uid = secrets.token_hex(16)
        tmp = self.transfers.root / (uid + ".part")
        async with self.io:
            try:
                async with asyncio.timeout(180):
                    with tmp.open("xb") as f:
                        async for block in req.content.iter_chunked(131072):
                            if f.tell() + len(block) > limit:
                                raise Problem(tr("Файл слишком большой.", "File too large."), 413)
                            await asyncio.to_thread(f.write, block)
                        size = f.tell()
                if not size:
                    raise Problem(tr("Пустой файл.", "Empty file."))
                return response(await self.accept_file(req, tmp, name, voice))
            finally:
                tmp.unlink(missing_ok=True)

    def attachment(self, tid, data):
        key = data.get("file", "")
        if data.get("photo") is True:
            return self.lib.chat_images.open(tid, key, self.lib.images(tid))
        return self.lib.files(tid).open(key)

    async def download(self, req):
        data = await json_body(req)
        with contextlib.ExitStack() as stack:
            if req.path.endswith("/apk"):
                if not self.apk.is_file():
                    raise Problem(tr("Сборка ещё не опубликована.", "Build not yet available."), 404)
                file = stack.enter_context(self.apk.open("rb"))
                if data.get("sha256") != (await asyncio.to_thread(self._apk_info, file))["sha256"]:
                    raise Problem(
                        tr(
                            "Вышла новая версия. Проверьте обновления ещё раз.",
                            "A new version is available. Check for updates again.",
                        ),
                        409,
                    )
                file.seek(0)
            else:
                tid = data.get("chat", "")
                await self.lib.chat(tid)
                _, file = stack.enter_context(self.attachment(tid, data))
            size = os.fstat(file.fileno()).st_size
            if mobile(req):
                block = negotiated(req)
                pos = offset(data.get("offset", 0), max(1, size), block)
                file.seek(pos)
                return web.Response(
                    body=await asyncio.to_thread(file.read, block),
                    content_type="application/octet-stream",
                    headers={**HEADER, OFFSET: str(pos), TOTAL: str(size), BLOCK_HEADER: str(block)},
                )
            res = web.StreamResponse(
                headers={
                    "Content-Type": "application/octet-stream",
                    "Cache-Control": "no-store",
                    "Content-Length": str(size),
                }
            )
            await res.prepare(req)
            try:
                while block := await asyncio.to_thread(file.read, 65536):
                    await res.write(block)
                await res.write_eof()
            except ConnectionError:
                # Headers are on the wire already. A second JSON response cannot be sent.
                res.force_close()
                logging.debug("Client disconnected during download")
            return res

    async def _sweep_transfers(self, app):
        """Bound temporary data even when the phone never reconnects."""

        async def sweep():
            while True:
                await asyncio.sleep(SWEEP_INTERVAL)
                self.transfers.expire()

        task = asyncio.create_task(sweep())
        try:
            yield
        finally:
            task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await task

    async def close(self, app):
        try:
            await self.jobs.close()
        finally:
            self.transfers.expire(close=True)

    def app(self):
        app = web.Application(
            client_max_size=MAX_JSON, middlewares=[self.guard], handler_args={"auto_decompress": False}
        )
        app.router.add_post("/v1/pair", self.pair)
        app.router.add_post("/v1/part", self.part)
        for key in ("upload", "voice"):
            app.router.add_post("/v1/" + key, self.upload)
        for key in ("download", "apk"):
            app.router.add_post("/v1/" + key, self.download)
        app.router.add_post("/v1/{op}", self.command)
        app.cleanup_ctx.append(self._sweep_transfers)
        app.on_cleanup.append(self.close)
        return app
