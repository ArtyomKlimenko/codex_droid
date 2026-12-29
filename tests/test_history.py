"""Keep chat text and attachment identity stable across pages, locales and missing files."""

import asyncio
import io
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from codex_droid.codex_adapter import _history_turn
from codex_droid.lang import language
from codex_droid.library import Problem
from tests.fixture import make


class History(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        scope = patch.dict(os.environ)
        scope.start()
        self.addCleanup(scope.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.service = make(Path(tmp.name))
        self.addAsyncCleanup(self.service.close, None)
        self.lib = self.service.lib
        self.tid = "mobile0"
        self.fake = self.lib.adapter
        self.files = self.lib.files(self.tid)

    async def test_late_history_does_not_refill_invalidated_cache(self):
        started = asyncio.Event()
        finish = asyncio.Event()

        async def late(*args, **kwargs):
            started.set()
            await finish.wait()
            return ["Codex · earlier"], None

        with patch.object(self.fake, "history_page", late):
            old = asyncio.create_task(self.lib.history(self.tid))
            await asyncio.wait_for(started.wait(), 2)
            self.lib.invalidate(self.tid)
            self.fake.history[self.tid] = ["Codex · current"]
            finish.set()
            self.assertEqual((await old)["messages"][0]["text"], "earlier")
        self.assertEqual((await self.lib.history(self.tid))["messages"][0]["text"], "current")

    async def test_two_history_refreshes_cache_the_more_recent_request(self):
        for order in [(0, 1), (1, 0)]:
            ready = [asyncio.Event(), asyncio.Event()]
            finish = [asyncio.Event(), asyncio.Event()]
            ids = iter([0, 1])

            async def concurrent(*args, **kwargs):
                index = next(ids)
                ready[index].set()
                await finish[index].wait()
                return [f"Codex · version {index}"], None

            with patch.object(self.fake, "history_page", concurrent):
                reads = []
                for i in range(2):
                    reads.append(asyncio.create_task(self.lib.history(self.tid, force=True)))
                    await asyncio.wait_for(ready[i].wait(), 2)
                for i in order:
                    finish[i].set()
                    await reads[i]
            self.assertEqual((await self.lib.history(self.tid))["messages"][0]["text"], "version 1")

    async def test_locale_cache_and_links(self):
        doc = self.files.save("demo.txt", io.BytesIO(b"demo"))
        self.files.save("demo", io.BytesIO(b"unrelated"))
        self.fake.history[self.tid] = ["Codex · [[DROID_FILE:demo.txt]]", "Вы · [[DROID_FILE:demo.txt]]"]
        token = language.set("ru")
        try:
            ru = await self.lib.history(self.tid)
            language.set("en")
            en = await self.lib.history(self.tid)
            for page, title in ((ru, "Файл"), (en, "File")):
                bot, me = page["messages"]
                self.assertEqual(bot["text"], title + " · demo.txt")
                self.assertEqual(bot["attachments"], [doc.id])
                self.assertFalse(me.get("attachments"))
            self.lib.invalidate(self.tid)
            self.assertFalse(self.lib.history_cache)
        finally:
            language.reset(token)

    async def test_missing_and_invalid_file_preserve_remaining_text(self):
        lost = self.files.save("missing.txt", io.BytesIO(b"missing"))
        (self.files.directory / lost.id / lost.name).unlink()
        live = self.files.save("live.txt", io.BytesIO(b"surviving"))
        (self.files.directory / ("d" * 32)).symlink_to(self.files.directory / live.id)
        self.fake.history[self.tid] = ["Codex · hello\n[[DROID_FILE:missing.txt]]\n[[DROID_FILE:live.txt]]"]
        page = await self.lib.history(self.tid)
        self.assertIn("hello", page["messages"][0]["text"])
        self.assertTrue(page["messages"][0]["missing"])
        self.assertEqual(page["messages"][0]["attachments"], [live.id])
        self.assertEqual([f["id"] for f in page["files"]], [live.id])
        self.assertEqual(page["unavailable"], 2)
        self.assertEqual([f.id for f in self.files.list()], [live.id])
        with self.assertRaises(ValueError), self.files.open(lost.id):
            pass

    async def test_old_empty_page_and_cursor_scope(self):
        self.fake.history[self.tid] = []
        first = await self.lib.history(self.tid)
        self.assertFalse(first["messages"])
        self.assertTrue(first["older"])
        self.assertTrue((await self.lib.history(self.tid, first["older"]))["messages"])
        for tid, key in [("mobile1", first["older"]), (self.tid, "expired")]:
            with self.assertRaises(Problem) as ex:
                await self.lib.history(tid, key)
            self.assertEqual(ex.exception.status, 409)

    async def test_long_history_order(self):
        self.fake.history[self.tid] = ["Codex · " + str(i) for i in range(165)]
        all_rows, token = [], ""
        for _ in range(11):
            page = await self.lib.history(self.tid, token)
            all_rows[:0] = [int(msg["text"]) for msg in page["messages"]]
            token = page["older"]
        self.assertEqual(all_rows, list(range(165)))

    async def test_turn_identity_and_same_text_steer(self):
        def turn(key, messages):
            items = [dict(type="userMessage", content=[dict(type="text", text=s)]) for s in messages]
            return _history_turn({"id": key}, items, include_images=True)[1]

        self.fake.history[self.tid] = turn("first", ["same"]) + turn("second", ["same", "steer"])
        page = await self.lib.history(self.tid)
        self.assertEqual([m["text"] for m in page["messages"]], ["same", "same", "steer"])
        self.assertEqual([m["turnId"] for m in page["messages"]], ["first", "second", "second"])

    async def test_steer_correlates_with_job(self):
        jobs = self.service.jobs
        key = "test-job-00000000001"
        active = await jobs.start(dict(id=key, chat=self.tid, text="hold"))
        try:
            await jobs.steer(dict(id=key, text="steer"))
            data = await self.lib.history(self.tid)
            self.assertTrue(active["turnId"])
            self.assertEqual([r["turnId"] for r in data["messages"][-2:]], [active["turnId"]] * 2)
            self.assertEqual(jobs.details(key)["turnId"], active["turnId"])
        finally:
            jobs.stop(key)
            await jobs.tasks[key]
