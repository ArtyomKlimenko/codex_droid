"""Keep chat text and attachment identity stable across pages, locales and missing files."""

import asyncio
import io
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from codex_droid.chat_files import published_attachments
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

    async def test_generated_picture_without_final_text_and_outbox_markdown(self):
        home = self.fake.root
        image = home / "generated_images" / self.tid / "ig_output.png"
        image.parent.mkdir(parents=True)
        image.write_bytes(b"\x89PNG\r\n\x1a\n" + b"demo")
        item = dict(type="imageGeneration", status="completed", savedPath=str(image))
        self.fake.history[self.tid] = _history_turn({"id": "turn1"}, [item], include_images=True)[1]
        (row,) = (await self.lib.history(self.tid))["messages"]
        self.assertEqual(row["role"], "bot")
        self.assertEqual(row["turnId"], "turn1")
        self.assertEqual(row["images"][0]["name"], image.name)
        self.assertNotIn(str(home), str(row))
        self.assertFalse(_history_turn({"id": "turn1"}, [item])[1])

        self.fake.history[self.tid] = [
            f'Codex · Done\n:codex-file-citation{{path="{image}" purpose="output"}}',
            f'Codex · :codex-file-citation{{path="{image}" purpose="input"}}',
        ]
        output, other = (await self.lib.history(self.tid, force=True))["messages"]
        self.assertEqual(output["images"], row["images"])
        self.assertEqual(output["text"], "Done")
        self.assertNotIn("images", other)

        outbox = home / "turn" / "files"
        outbox.mkdir(parents=True)
        (outbox / image.name).write_bytes(image.read_bytes())
        reply = f"![Image]({outbox / image.name})"
        self.assertIn(f"[[DROID_FILE:{image.name}]]", published_attachments(reply, outbox))
        self.assertEqual(published_attachments(f"![Image]({image})", outbox), f"![Image]({image})")

    async def test_project_picture_scope_and_file_checks(self):
        folder = Path(self.fake.records[self.tid]["cwd"])
        raw = b"\x89PNG\r\n\x1a\nexample"
        (folder / "good.png").write_bytes(raw)
        (folder / "fake.png").write_text("not an image")
        (folder / ".hidden.png").write_bytes(raw)
        outside = folder.parent / "other.png"
        outside.write_bytes(raw)
        (folder / "alias.png").symlink_to(outside)
        (folder / "link.png").hardlink_to(outside)
        (folder / "linked").symlink_to(folder)
        other = folder.parent / "generated_images" / "mobile1" / "image.png"
        other.parent.mkdir(parents=True)
        other.write_bytes(raw)
        refs = [
            "fake.png",
            ".hidden.png",
            str(outside),
            "../other.png",
            "alias.png",
            "link.png",
            "linked/good.png",
            "https://example.com/good.png",
            str(other),
        ]
        self.fake.history[self.tid] = [
            "Вы · good.png",
            "Codex · " + "\n".join(refs),
            "Codex · good.png",
            ("Вы · Test\n[Изображение]", [str(folder / "good.png")], "turn2"),
            f"Codex · Preview: {folder / 'good.png'}.",
        ]
        user, ignored, shared, desktop, inline = (await self.lib.history(self.tid))["messages"]
        self.assertNotIn("images", user)
        self.assertNotIn("images", ignored)
        self.assertEqual(shared["images"][0]["name"], "good.png")
        self.assertEqual(desktop["images"], shared["images"])
        self.assertEqual(desktop["text"], "Test")
        self.assertEqual(inline["images"], shared["images"])
        self.assertEqual(inline["text"], "Preview: good.png.")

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

    async def test_replay_keeps_one_snapshot_and_its_attachment_versions(self):
        doc = self.files.save("result.txt", io.BytesIO(b"first version"))
        raw = ["Codex · [[DROID_FILE:result.txt]]", *(f"Codex · {i}" for i in range(32))]
        self.fake.history[self.tid] = raw
        with patch.object(self.fake, "history_page", wraps=self.fake.history_page) as read:
            first = await self.lib.history(self.tid)
            self.fake.history[self.tid] = ["Codex · changed"]
            self.files.save("result.txt", io.BytesIO(b"second version"))
            second = await self.lib.history(self.tid, first["older"])
            replay = await self.lib.history(self.tid, first["older"])
            self.assertEqual(second["messages"], replay["messages"])
            self.assertEqual([int(row["text"]) for row in replay["messages"]], list(range(16)))
            for page in (second, replay):
                last = await self.lib.history(self.tid, page["older"])
                self.assertEqual(last["messages"][0]["attachments"], [doc.id])
            read.assert_awaited_once()
            older = await self.lib.history(self.tid, last["older"])
            self.assertFalse(older["older"])
            self.assertEqual(read.await_count, 2)

    async def test_first_page_never_returns_an_evicted_continuation(self):
        self.fake.history[self.tid] = [f"Codex · {i}" for i in range(17)]
        first = await self.lib.history(self.tid)
        self.lib.cursors.clear()  # Other conversations exhausted the bounded cursor cache.
        with self.assertRaises(Problem) as ex:
            await self.lib.history(self.tid, first["older"])
        self.assertEqual(ex.exception.status, 409)
        refreshed = await self.lib.history(self.tid)
        self.assertEqual(refreshed["messages"], first["messages"])
        previous = await self.lib.history(self.tid, refreshed["older"])
        self.assertEqual([row["text"] for row in previous["messages"]], ["0"])

    async def test_history_continuation_is_locale_specific(self):
        current = language.set("en")
        try:
            first = await self.lib.history(self.tid)
            language.set("ru")
            with self.assertRaises(Problem) as ex:
                await self.lib.history(self.tid, first["older"])
            self.assertEqual(ex.exception.status, 409)
            language.set("en")
            self.assertTrue((await self.lib.history(self.tid, first["older"]))["messages"])
        finally:
            language.reset(current)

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
