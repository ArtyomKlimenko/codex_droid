import asyncio
import base64
import hashlib
import json
import os
import secrets
import sqlite3
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch
from urllib.parse import quote
from zipfile import ZipFile

from aiohttp.test_utils import TestClient, TestServer

from codex_droid import __version__
from codex_droid.pairing import ATTEMPTS, LIFETIME, Pairing
from tests.fixture import make


class Enrollment(unittest.TestCase):
    def setUp(self):
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.pair = Pairing(Path(state.name))
        self.secret = secrets.token_hex(32)

    def test_device_changes_only_after_success(self):
        code = self.pair.issue()
        self.assertRegex(code, r"^[0-9]{10}$")
        self.assertFalse(self.pair.valid(self.secret))
        self.assertFalse(self.pair.enroll(code, "short"))
        self.assertTrue(self.pair.enroll(code, self.secret))
        self.assertFalse(self.pair.enroll(code, secrets.token_hex(32)))
        self.assertTrue(self.pair.valid(self.secret))
        code = self.pair.issue()
        self.assertTrue(self.pair.valid(self.secret))
        second = secrets.token_hex(32)
        self.assertTrue(self.pair.enroll(code, second))
        self.assertFalse(self.pair.valid(self.secret))
        self.assertFalse(self.pair.revoke(self.secret))
        self.assertTrue(self.pair.valid(second))
        self.assertNotIn(second.encode(), self.pair.path.read_bytes())
        self.assertTrue(self.pair.revoke())
        self.assertFalse(self.pair.valid(second))

    def test_short_lived(self):
        code = self.pair.issue()
        with patch("codex_droid.pairing.time.time", return_value=time.time() + LIFETIME + 1):
            self.assertFalse(self.pair.enroll(code, self.secret))

    def test_code_exhausted(self):
        code = self.pair.issue()
        for i in range(ATTEMPTS):
            self.assertFalse(self.pair.enroll(str((int(code) + 1) % 10**10).zfill(10), self.secret))
        self.assertFalse(self.pair.enroll(code, self.secret))

    def test_only_one_device_wins(self):
        code = self.pair.issue()
        with ThreadPoolExecutor(4) as pool:
            outcomes = list(pool.map(lambda x: self.pair.enroll(code, secrets.token_hex(32)), range(4)))
        self.assertEqual(sum(outcomes), 1)


class DroidApi(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        env = patch.dict(os.environ, clear=False)
        env.start()
        self.addCleanup(env.stop)
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.root = Path(state.name)
        self.s = make(self.root, delay=0.015)
        self.app = TestClient(TestServer(self.s.app()))
        await self.app.start_server()
        self.addAsyncCleanup(self.app.close)
        self.secret = secrets.token_hex(32)
        self.headers = {"Authorization": "Bearer " + self.secret}
        self.code = self.s.pairing.issue()
        await self.post("pair", dict(code=self.code, secret=self.secret), anon=True)
        self.fake = self.s.lib.adapter

    async def post(self, name, data=None, status=200, anon=False):
        headers = {} if anon else self.headers
        async with self.app.post("/v1/" + name, json=data or {}, headers=headers) as res:
            j = await res.json()
            self.assertEqual(res.status, status, (name, j.get("error", "")))
            return j

    async def task(self, text, chat="mobile0", **params):
        payload = dict(id=secrets.token_hex(16), text=text, chat=chat)
        payload.update(params)
        return await self.post("start", payload)

    async def wait(self, job, state, old=""):
        async with asyncio.timeout(3):
            while True:
                data = await self.post("job", dict(id=job["id"]))
                if data["state"] == state and (not old or data["question"]["id"] != old):
                    return data
                await asyncio.sleep(0.01)

    async def test_small_anonymous_pairing_body(self):
        code = self.s.pairing.issue()
        payload = dict(code=code, secret=secrets.token_hex(32))
        await self.post("pair", dict(**payload, padding="x" * 1024), 400, True)
        async with self.app.post("/v1/pair", json=payload, headers={"Content-Encoding": "gzip"}) as res:
            self.assertEqual(res.status, 415)
        self.assertTrue(self.s.pairing.valid(self.secret))
        await self.post("pair", payload, anon=True)

    async def test_home_identifies_new_chat_before_next_sync(self):
        started = await self.task("distinct title for new chat", chat="")
        done = await self.wait(started, "done")
        page = await self.post("home", dict(pageSize=10, force=True, linkJobs=True))
        self.assertIn(done["chat"], {c["id"] for c in page["chats"]})
        self.assertEqual(page["jobChats"], {started["id"]: done["chat"]})
        self.assertNotIn("jobChats", await self.post("home", dict(pageSize=10)))
        other = await self.post("home", dict(pageSize=10, query="Погоды", linkJobs=True))
        self.assertEqual(other["jobChats"], {})

    async def test_authorization(self):
        await self.post("home", status=401, anon=True)
        await self.post("start", status=401, anon=True)
        await self.post("start_full", status=401, anon=True)
        await self.post("pair", dict(code=self.code, secret=secrets.token_hex(32)), 403, True)
        await self.post("unpair")
        for op in (
            "home",
            "sync",
            "limits",
            "fork",
            "job",
            "thread",
            "upload",
            "download",
            "preview",
            "version",
            "apk",
            "voice",
            "steer",
            "live",
        ):
            await self.post(op, status=401)

    async def test_pairing_storage_runs_outside_the_event_loop(self):
        on_loop = threading.get_ident()
        calls = []

        def watch(operation):
            def invoke(*args):
                calls.append((operation.__name__, threading.get_ident() == on_loop))
                return operation(*args)

            return invoke

        pairing = self.s.pairing
        with (
            patch.object(pairing, "valid", watch(pairing.valid)),
            patch.object(pairing, "enroll", watch(pairing.enroll)),
            patch.object(pairing, "revoke", watch(pairing.revoke)),
        ):
            await self.post("sync")
            await self.post("unpair")
            await self.post("sync", status=401)
            code = pairing.issue()
            await self.post("pair", dict(code=code, secret=self.secret), anon=True)
        self.assertEqual({name for name, _ in calls}, {"valid", "enroll", "revoke"})
        self.assertFalse(any(same_thread for _, same_thread in calls))

    async def test_busy_pairing_store_does_not_disconnect_the_device_or_dispatch(self):
        key = secrets.token_hex(16)
        data = dict(id=key, chat="mobile0", text="fixture")
        with (
            patch.object(self.s.pairing, "valid", side_effect=sqlite3.OperationalError("private path")),
            self.assertLogs(level="WARNING") as logs,
        ):
            result = await self.post("start", data, 503)
        self.assertNotIn("private path", str(logs.output) + str(result))
        self.assertIsNone(self.s.jobs.find(key))
        self.assertEqual(self.fake.count, 0)
        await self.post("sync")

    async def test_revocation_during_a_read_discards_the_response(self):
        started = asyncio.Event()
        complete = asyncio.Event()

        async def hold():
            started.set()
            await complete.wait()
            return {"text": "old result"}

        with patch.object(self.fake, "usage", hold):
            pending = asyncio.create_task(self.post("limits", status=401))
            try:
                await asyncio.wait_for(started.wait(), 2)
                await self.post("unpair")
            finally:
                complete.set()
            self.assertNotIn("old result", str(await pending))

    async def test_updates_follow_the_published_build_without_restart(self):
        self.s.apk = self.root / "latest.apk"

        def publish(code, channel="release"):
            with ZipFile(self.s.apk, "w") as archive:
                archive.writestr(
                    "res/raw/droid_release.json",
                    json.dumps(dict(channel=channel, version=f"1.{code}", code=code)),
                )

        publish(5)
        with patch("codex_droid.server.hashlib.file_digest", wraps=hashlib.file_digest) as hashed:
            first = await self.post("version")
            self.assertEqual((await self.post("home", dict(checkUpdate=True)))["update"], first)
            self.assertEqual(first["size"], self.s.apk.stat().st_size)
            async with self.app.post(
                "/v1/apk", headers=self.headers, json={"sha256": first["sha256"]}
            ) as r:
                self.assertEqual(await r.read(), self.s.apk.read_bytes())
            self.assertEqual(hashed.call_count, 1)
            publish(6)
            await self.post("apk", dict(sha256=first["sha256"]), 409)
            self.assertEqual((await self.post("version"))["code"], 6)
            self.assertEqual(hashed.call_count, 2)
        publish(7, "test")
        await self.post("version", status=503)
        self.assertNotIn("update", await self.post("home", dict(checkUpdate=True)))

    async def test_photo_stays_with_new_chat_after_cleanup_and_preview_is_scoped(self):
        raw = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        )
        async with self.app.post(
            "/v1/upload", headers={**self.headers, "X-File-Name": "photo.png"}, data=raw
        ) as r:
            uid = (await r.json())["id"]
        done = await self.wait(await self.task("Посмотри", chat="", uploads=[uid]), "done")
        tid = done["chat"]
        self.assertFalse((self.s.jobs.inbox / uid).exists())
        path = Path(self.fake.history[tid][0][1][0])
        self.assertEqual(path.read_bytes(), raw)
        self.assertTrue(path.is_relative_to(self.root / "images"))
        message = (await self.post("thread", dict(chat=tid)))["messages"][0]
        self.assertEqual(message["text"], "Посмотри")
        img = message["images"][0]
        self.assertEqual(img["name"], "photo.png")
        self.assertNotIn(str(self.root), json.dumps(message))
        self.assertEqual(self.s.lib.image_refs("mobile0", [str(path), "/tmp/some-image"]), [])
        params = dict(chat=tid, file=img["id"], photo=True)
        async with self.app.post("/v1/download", headers=self.headers, json=params) as r:
            self.assertEqual(await r.read(), raw)
        await self.post("download", {**params, "photo": False}, 400)
        await self.post("preview", {**params, "chat": "mobile0"}, 400)
        await self.post("preview", {**params, "file": "../inbox"}, 400)
        with patch("codex_droid.server.preview", return_value={"jpeg": "preview"}) as render:
            self.assertEqual((await self.post("preview", params))["jpeg"], "preview")
            self.assertFalse(render.call_args.args[1])

    async def test_project_picture_preview_and_original_are_bound_to_chat_and_version(self):
        tid = "mobile0"
        project = Path(self.fake.records[tid]["cwd"])
        image = project / "результат с пробелами.png"
        raw = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
        )
        image.write_bytes(raw)
        self.fake.history[tid] = [f"Codex · Готово\n![Карта]({quote(str(image))})\n`{image}`"]
        row = (await self.post("thread", dict(chat=tid)))["messages"][0]
        self.assertEqual(row["text"], "Готово\nКарта")
        self.assertNotIn(str(self.root), json.dumps(row))
        (photo,) = row["images"]
        self.assertEqual(photo["name"], image.name)
        self.assertEqual(photo["size"], len(raw))
        args = dict(chat=tid, photo=True, file=photo["id"])
        expected = hashlib.sha256(f"{tid}\0{photo['name']}\0".encode() + raw).hexdigest()[:32]
        self.assertEqual(photo["id"], expected)
        preview = await self.post("preview", args)
        self.assertTrue(base64.b64decode(preview["jpeg"]).startswith(b"\xff\xd8"))
        async with self.app.post("/v1/download", headers=self.headers, json=args) as res:
            self.assertEqual(await res.read(), raw)
        await self.post("download", {**args, "chat": "mobile1"}, 400)
        await self.post("download", {**args, "photo": False}, 400)
        await self.post("preview", {**args, "file": str(image)}, 400)
        image.write_bytes(raw + b"edited")
        await self.post("download", args, 400)
        await self.post("preview", args, 400)
        newer = (await self.post("thread", dict(chat=tid, force=True)))["messages"][0]["images"][0]
        self.assertNotEqual(newer["id"], photo["id"])

    async def test_browse_and_resume(self):
        await self.post("thread", dict(chat="unknown"), 404)
        h = await self.post("home")
        self.assertEqual(h["bridgeVersion"], __version__)
        self.assertEqual(len(h["folders"]), 6)
        self.assertEqual(len(h["chats"]), 206)
        first = await self.post("thread", dict(chat="mobile0"))
        self.assertEqual([x["role"] for x in first["messages"]], ["me", "bot", "me", "bot"])
        earlier = await self.post("thread", dict(chat="mobile0", cursor=first["older"]))
        self.assertTrue(earlier["messages"][-1]["continuation"])
        self.assertTrue(all(len(item["text"]) <= 4800 for item in earlier["messages"]))
        self.assertFalse(earlier["older"])
        await self.post("thread", dict(chat="mobile1", cursor=first["older"]), 409)
        usage = await self.post("limits")
        self.assertTrue(usage["text"])
        self.assertIn("82%", usage["summary"])
        self.assertFalse(usage["blocked"])
        self.assertGreater((await self.post("version"))["code"], 0)

    async def test_validation(self):
        for bad in (
            dict(id="x"),
            dict(id=[]),
            dict(text=[]),
            dict(id=secrets.token_hex(), uploads=[1]),
            dict(id=secrets.token_hex(), uploads=["../file"]),
            dict(id=secrets.token_hex(), text=""),
            dict(id=secrets.token_hex(), text="x", folder="noFolder"),
        ):
            await self.post("start", bad, 400)
        for bad in (dict(model="bogus"), dict(model="gpt-6.2-sol", effort="xhigh")):
            await self.post(
                "start", dict(id=secrets.token_hex(), chat="mobile1", text="question", **bad), 409
            )
        self.assertFalse(self.s.jobs.live)
        self.assertEqual(self.fake.count, 0)

    async def test_unicode_limits(self):
        for char in ("Я", "💬"):
            for n in (79999, 80000, 80001):
                text = char * n
                data = dict(id=secrets.token_hex(16), text=text, chat="mobile0")
                if n > 80000:
                    self.assertIn("80000", (await self.post("start", data, 400))["error"])
                else:
                    job = await self.post("start", data)
                    await self.wait(job, "done")
                    self.assertEqual(self.fake.received[-1][0], text)
            job = await self.task("slow")
            for n in (15999, 16000, 16001):
                payload = dict(id=job["id"], text=char * n)
                if n > 16000:
                    self.assertIn("16000", (await self.post("steer", payload, 400))["error"])
                else:
                    await self.post("steer", payload)
                    self.assertEqual(self.fake.steers[-1], payload["text"])
            await self.post("stop", dict(id=job["id"]))
            await self.wait(job, "stopped")
            for n in (11999, 12000):
                job = await self.task("question")
                q = (await self.wait(job, "question"))["question"]
                payload = dict(id=job["id"], question=q["id"])
                future = self.s.jobs.answers[job["id"]]
                error = await self.post("answer", dict(payload, text=char * 12001), 400)
                self.assertIn("12000", error["error"])
                self.assertFalse(future.done())
                text = char * (n - 2) + "  "
                await self.post("answer", dict(payload, text=text))
                self.assertEqual(await future, text)
                await self.wait(job, "done")

    async def test_new_chat_is_reachable_by_request_until_catalog_catches_up(self):
        folder = (await self.post("home"))["folders"][0]["id"]
        payload = dict(id=secrets.token_hex(16), folder=folder, text="Проверить новый чат")
        release = asyncio.Event()
        dispatch = self.fake.run

        async def delayed(*args, **kwargs):
            await release.wait()
            return await dispatch(*args, **kwargs)

        self.fake.run = delayed
        try:
            started = await self.post("start", payload)
            self.assertEqual(started["chat"], "")
            pending = (await self.post("sync"))["jobs"][0]
            self.assertEqual((pending["id"], pending["folder"]), (payload["id"], folder))
            self.assertEqual((await self.post("job", {"id": pending["id"]}))["prompt"], payload["text"])
            self.assertEqual((await self.post("start", payload))["id"], pending["id"])
        finally:
            release.set()
        done = await self.wait(started, "done")
        self.assertEqual(self.fake.count, 1)
        self.assertEqual((await self.post("sync"))["jobs"][0]["chat"], done["chat"])
        recent = await self.post("home", {"folder": folder, "pageSize": 10})
        self.assertEqual([row["id"] for row in recent["chats"]].count(done["chat"]), 1)

    async def test_rejected_new_chat_keeps_the_original_prompt_for_explicit_restore(self):
        async def unavailable(*args, **kwargs):
            raise RuntimeError("offline test")

        self.fake.run = unavailable
        prompt = "Сначала проверь проект.\n" + "Пример длинного запроса " * 70
        with self.assertLogs(level="WARNING"):
            started = await self.task(prompt, chat="")
            failed = await self.wait(started, "failed")
        self.assertTrue(failed["recoverable"])
        self.assertEqual((failed["chat"], failed["prompt"]), ("", prompt))
        summary = (await self.post("sync"))["jobs"][0]
        self.assertTrue(summary["recoverable"])
        self.assertNotIn("prompt", summary)
        self.assertEqual(summary["id"], started["id"])

    async def test_new_chat_with_effort(self):
        h = await self.post("home")
        first = h["folders"][0]
        self.assertTrue(first["create"])
        settings = await self.post("settings", dict(folder=first["id"]))
        model = settings["models"][0]["model"]
        j = await self.task("Изучить проект", chat="", folder=first["id"], model=model, effort="xhigh")
        done = await self.wait(j, "done")
        refreshed = await self.post("home")
        target = next(c for c in refreshed["chats"] if c["id"] == done["chat"])
        self.assertEqual(target["folder"], first["id"])
        self.assertEqual((target["model"], target["effort"]), (model, "xhigh"))
        self.assertTrue(done["changes"][0]["diff"])
        self.assertTrue(done["files"])

    async def test_full_access_is_an_explicit_new_chat_choice(self):
        self.assertTrue((await self.post("settings"))["new_chat_access"])
        self.assertFalse((await self.post("settings", dict(chat="mobile0")))["new_chat_access"])
        payload = dict(id=secrets.token_hex(16), text="New chat")
        await self.post("start_full", payload, 400)
        await self.post("start_full", dict(payload, access="full", chat="mobile0"), 400)
        await self.post("start", dict(payload, access="full"), 400)
        self.assertEqual(self.fake.count, 0)
        with patch.object(self.fake, "run", wraps=self.fake.run) as run:
            started = await self.post("start_full", dict(payload, access="full"))
            self.assertEqual(started["access"], "full")
            done = await self.wait(started, "done")
            self.assertEqual(done["access"], "full")
            self.assertTrue(run.await_args.kwargs["full_access"])
            replay = await self.post("start_full", dict(payload, access="full"))
            self.assertEqual(replay["chat"], done["chat"])
            await self.post("start", payload, 409)
            self.assertEqual(run.await_count, 1)

    async def test_question_and_approval(self):
        j = await self.task("question approval")
        ask = (await self.wait(j, "question"))["question"]
        self.assertEqual(len(ask["choices"]), 3)
        self.assertTrue(ask["custom"])
        await self.post("answer", dict(id=j["id"], question=ask["id"], text="Выбери текст"))
        permission = (await self.wait(j, "question", old=ask["id"]))["question"]
        self.assertTrue(permission["approval"])
        self.assertFalse(permission["custom"])
        await self.post("answer", dict(id=j["id"], question=ask["id"], choice=0), 409)
        for args in [dict(text="Разрешить один раз"), dict(choice=True), dict(choice=-1), dict(choice=2)]:
            await self.post("answer", dict(id=j["id"], question=permission["id"], **args), 400)
        await self.post("answer", dict(id=j["id"], question=permission["id"], choice=1))
        done = await self.wait(j, "done")
        self.assertIn("Выбери текст · Отклонить", done["result"])
        self.assertIsNone(done["question"])

    async def test_parallel_stop_steer_retry(self):
        j = await self.task("slow")
        self.assertEqual(j["id"], (await self.task("slow", id=j["id"]))["id"])
        await self.post("start", dict(id=secrets.token_hex(), text="new", chat="mobile0"), 409)
        second = await self.task("parallel", "mobile1")
        await self.post("steer", dict(id=j["id"], text="update"))
        self.assertEqual(self.fake.steers, ["update"])
        self.assertEqual(self.fake.count, 2)
        await self.wait(second, "done")
        sync = await self.post("sync")
        self.assertEqual(len(sync["jobs"]), 2)
        self.assertNotIn("prompt", sync["jobs"][0])
        pending = asyncio.create_task(self.post("sync", dict(wait=True, since=sync["version"])))
        await asyncio.sleep(0.005)
        await self.post("stop", dict(id=j["id"]))
        changed = await asyncio.wait_for(pending, 2)
        self.assertNotEqual(changed["version"], sync["version"])
        await self.wait(j, "stopped")
        self.assertNotIn(j["id"], self.s.jobs.live)
        await self.post("steer", dict(id=j["id"], text="late"), 409)

    async def test_file_round_trip_and_isolation(self):
        content = "тест".encode()
        async with self.app.post(
            "/v1/upload", headers={**self.headers, "X-File-Name": quote("заметки.txt")}, data=content
        ) as res:
            self.assertEqual(res.status, 200)
            upload = (await res.json())["id"]
        self.assertEqual((self.s.jobs.inbox / upload).read_bytes(), content)
        j = await self.task("Проверь", uploads=[upload])
        done = await self.wait(j, "done")
        self.assertFalse((self.s.jobs.inbox / upload).exists())
        documents = (await self.post("files", dict(chat="mobile0")))["files"]
        self.assertEqual(documents[0]["name"], "Ответ.txt")
        args = dict(chat="mobile0", file=done["files"][0])
        async with self.app.post("/v1/download", headers=self.headers, json=args) as res:
            self.assertEqual(res.status, 200)
            self.assertTrue((await res.read()).startswith("Проверка".encode()))
        await self.post("download", {**args, "chat": "mobile1"}, 400)
        await self.post("download", dict(chat="mobile0", file="../test"), 400)

    async def test_discard_and_voice(self):
        async with self.app.post("/v1/upload", headers=self.headers, data=b"abc") as res:
            uid = (await res.json())["id"]
        await self.post("discard", dict(id=uid))
        self.assertFalse((self.s.jobs.inbox / uid).exists())
        with patch("codex_droid.server.transcribe", return_value="Тест речи"):
            async with self.app.post("/v1/voice", headers=self.headers, data=b"m4a") as res:
                self.assertEqual((await res.json())["text"], "Тест речи")
        self.assertEqual(list(self.s.jobs.inbox.iterdir()), [])

    async def test_reply_while_updating(self):
        j = await self.task("question")
        await self.wait(j, "question")
        await self.post("stop", dict(id=j["id"]))
        done = await self.wait(j, "stopped")
        self.assertIsNone(done["question"])
        self.assertNotIn(j["id"], self.s.jobs.answers)


if __name__ == "__main__":
    unittest.main()
