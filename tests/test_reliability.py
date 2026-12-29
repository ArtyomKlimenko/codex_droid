"""Faults at the boundaries between admission, execution, persistence and recovery."""

import asyncio
import json
import os
import sqlite3
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from codex_droid.codex_adapter import CheckQueue, ExternalTurn, RpcError
from codex_droid.jobs import Jobs
from codex_droid.lang import language
from codex_droid.library import Problem
from tests.fixture import make


class JobReliability(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        scope = patch.dict(os.environ)
        scope.start()
        self.addCleanup(scope.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.service = make(Path(tmp.name), delay=0.01)
        self.addAsyncCleanup(self.service.close, None)
        self.jobs = self.service.jobs
        self.db = self.jobs.db
        self.fake = self.service.lib.adapter
        self.id = "audit-test-turn-00001"
        self.request = dict(id=self.id, chat="mobile0", text="test")

    def read_only(self, enabled):
        self.db.execute("PRAGMA query_only=" + ("ON" if enabled else "OFF"))

    async def snapshot(self):
        return {r["id"]: r for r in (await self.jobs.sync("", False))["jobs"]}

    def assert_released(self):
        for table in (self.jobs.live, self.jobs.tasks, self.jobs.answers, self.jobs.steers):
            self.assertNotIn(self.id, table)

    async def test_admission_failure_and_replay(self):
        self.read_only(True)
        try:
            with self.assertRaises((sqlite3.Error, Problem)):
                await self.jobs.start(self.request)
        finally:
            self.read_only(False)
        self.assert_released()
        self.assertFalse(self.db.in_transaction)
        self.assertNotIn(self.id, await self.snapshot())
        self.assertIsNone(self.jobs.find(self.id))
        await self.jobs.start(self.request)
        await self.jobs.start(self.request)
        await self.jobs.tasks[self.id]
        self.assertEqual(self.fake.count, 1)
        self.assertEqual((await self.jobs.start(self.request))["state"], "done")
        self.assert_released()

    async def test_stop_with_read_only_db(self):
        await self.jobs.start(dict(self.request, text="hold"))
        task = self.jobs.tasks[self.id]
        self.read_only(True)
        try:
            self.assertTrue(self.jobs.stop(self.id)["ok"])
            self.assertTrue(task.cancelling())
            self.assertEqual((await self.snapshot())[self.id]["state"], "stopping")
            await asyncio.wait_for(task, 2)
            self.assert_released()
            self.assertEqual((await self.snapshot())[self.id]["state"], "stopped")
            self.assertEqual(self.jobs.find(self.id)["state"], "stopped")
        finally:
            self.read_only(False)

    async def test_completion_with_read_only_db(self):
        run = self.fake.run

        async def finish(*args, **kwargs):
            result = await run(*args, **kwargs)
            self.read_only(True)
            return result

        self.fake.run = finish
        try:
            await self.jobs.start(self.request)
            await self.jobs.tasks[self.id]
            self.assert_released()
            self.assertEqual(self.jobs.find(self.id)["state"], "done")
            self.assertEqual((await self.snapshot())[self.id]["state"], "done")
            self.assertEqual((await self.jobs.start(self.request))["state"], "done")
            self.assertEqual(self.fake.count, 1)
        finally:
            self.read_only(False)
        await self.jobs.sync("", False)
        row = self.db.execute("SELECT data FROM job WHERE id=?", (self.id,)).fetchone()
        self.assertEqual(json.loads(row[0])["state"], "done")

    async def test_external_turn_not_marked_stopped_or_safe_to_resend(self):
        async def running(tid, text, event, **options):
            await event("session", tid)
            try:
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                raise ExternalTurn("desktop controls this turn") from None

        self.fake.run = running
        await self.jobs.start(self.request)
        task = self.jobs.tasks[self.id]
        self.jobs.stop(self.id)
        await task
        self.assert_released()
        details = self.jobs.details(self.id)
        self.assertEqual(details["reason"], "external_turn")
        self.assertEqual(details["state"], "failed")
        self.assertFalse(details.get("recoverable"))
        self.assertEqual((await self.snapshot())[self.id]["reason"], "external_turn")

    async def test_queue_uncertainty_is_localized_and_never_resent(self):
        async def ambiguous(tid, text, event, **options):
            self.fake.count += 1
            await event("session", tid)
            raise CheckQueue("unknown")

        self.fake.run = ambiguous
        await self.jobs.start(self.request)
        if self.id in self.jobs.tasks:
            await self.jobs.tasks[self.id]
        self.assertEqual((await self.jobs.start(self.request))["reason"], "check_queue")
        self.assertEqual(self.fake.count, 1)
        token = language.set("en")
        try:
            self.assertIn("queue", self.jobs.details(self.id)["phase"])
        finally:
            language.reset(token)

    async def test_failed_dispatch_is_recoverable(self):
        with patch("codex_droid.jobs.asyncio.create_task", side_effect=RuntimeError("dispatcher closed")):
            result = await self.jobs.start(self.request)
        self.assertEqual(result["state"], "failed")
        self.assert_released()
        self.assertEqual(self.fake.count, 0)
        self.assertEqual((await self.jobs.start(self.request))["state"], "failed")

    async def test_recover_only_before_session(self):
        uid = "audit-attachment-00000001"
        (self.jobs.inbox / uid).write_bytes(b"demo")
        self.jobs.uploaded(uid, "test.txt", 4)

        async def fail(tid, text, event, **kwargs):
            if text == "after":
                await event("session", tid)
            raise RpcError("test")

        self.fake.run = fail
        await self.jobs.start(dict(self.request, uploads=[uid]))
        await self.jobs.tasks[self.id]
        details = self.jobs.details(self.id)
        self.assertTrue(details["recoverable"])
        self.assertEqual(details["recoverFiles"][0]["id"], uid)
        self.assertNotIn("recoverFiles", (await self.snapshot())[self.id])
        self.jobs.remove_upload(uid)
        self.assertTrue(self.jobs.details(self.id)["expired"])
        self.assertFalse(self.jobs.details(self.id)["recoverFiles"])
        other = self.id + "2"
        await self.jobs.start(dict(self.request, text="after", id=other))
        if other in self.jobs.tasks:
            await self.jobs.tasks[other]
        self.assertEqual(self.jobs.details(other)["state"], "failed")
        self.assertFalse(self.jobs.details(other).get("recoverable"))
        self.assert_released()

    async def test_replay_checks_payload_even_after_a_restart(self):
        created = await self.jobs.start(self.request)
        self.assertNotIn("requestDigest", created)
        await self.jobs.tasks[self.id]
        await self.jobs.close()
        self.service.jobs = self.jobs = Jobs(self.service.lib)
        again = await self.jobs.start(dict(self.request, uploads=[], model="", effort="", mode=""))
        self.assertEqual(again["state"], "done")
        for edit in (
            dict(text="different"),
            dict(chat="mobile1"),
            dict(mode="plan"),
            dict(uploads=["different-attachment"]),
        ):
            with self.assertRaises(Problem) as failure:
                await self.jobs.start(dict(self.request, **edit))
            self.assertEqual(failure.exception.status, 409)
        self.assertNotIn("requestDigest", self.jobs.details(self.id))
        self.assertNotIn("requestDigest", (await self.snapshot())[self.id])
        self.assertEqual(self.fake.count, 1)

    async def test_restart_beyond_recent_window(self):
        now = int(time.time())
        for i, state in enumerate(["question", "run", "stopping"]):
            self.jobs.save(dict(id=self.id + str(i), started=now - 31 * 86400, state=state, chat="mobile0"))
        for i in range(101):
            self.jobs.save(dict(id=f"done-{i}", started=now - 101 + i, state="done", chat="mobile1"))
        await self.jobs.close()
        self.service.jobs = self.jobs = Jobs(self.service.lib)
        self.assertEqual(self.fake.count, 0)
        synced = await self.snapshot()
        for i in range(3):
            job = self.jobs.find(self.id + str(i))
            self.assertEqual(job["state"], "failed")
            self.assertIsNone(job.get("question"))
            self.assertEqual(job["reason"], "restarted")
            self.assertEqual(synced[job["id"]]["reason"], "restarted")
        token = language.set("en")
        try:
            self.assertIn("restarted", self.jobs.details(self.id + "0")["phase"])
        finally:
            language.reset(token)

    async def test_six_slots_and_question_cancel(self):
        for i in range(6):
            await self.jobs.start(
                dict(self.request, id=self.id + str(i), chat=f"mobile{i}", text="question")
            )
        with self.assertRaises(Problem):
            await self.jobs.start(dict(self.request, chat="mobile10"))
        async with asyncio.timeout(3):
            while len(self.jobs.answers) != 6:
                await asyncio.sleep(0.01)
        for key in list(self.jobs.tasks):
            self.jobs.stop(key)
        await asyncio.gather(*list(self.jobs.tasks.values()))
        self.assertFalse(self.jobs.live)
        self.assertFalse(self.jobs.answers)
        self.assertTrue(all(j["state"] == "stopped" for j in (await self.snapshot()).values()))
