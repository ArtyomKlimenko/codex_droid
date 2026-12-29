"""Simulate desktop ownership, same-chat follow-ups, cancellation and pickup races."""

import asyncio
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

from codex_droid.codex_adapter import CodexAdapter, IdleDesktop
from codex_droid.library import Problem
from tests.fixture import make


class ContinuingChat(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        env = patch.dict(os.environ)
        env.start()
        self.addCleanup(env.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.service = make(Path(tmp.name), delay=0.01)
        self.addAsyncCleanup(self.service.close, None)
        self.jobs = self.service.jobs
        self.adapter = self.service.lib.adapter
        self.first = dict(id="first-request-00001", chat="mobile0", text="one")
        self.next = dict(id="next-request-00002", chat="mobile0", text="two", after=self.first["id"])
        self.release = asyncio.Event()
        self.sent = []

        async def run(tid, text, event, **options):
            self.sent.append((tid, text))
            await event("session", tid)
            if text == "one":
                await self.release.wait()
            return tid, "ok"

        self.adapter.run = run

    async def test_one_waiting_follow_up_reuses_correct_chat(self):
        initial = await self.jobs.start(self.first)
        self.assertFalse(initial["steer"])
        self.assertTrue(initial["canQueue"])
        with self.assertRaises(Problem):
            await self.jobs.start(dict(self.next, chat="mobile1"))
        waiting = await self.jobs.start(self.next)
        self.assertEqual(waiting["after"], self.first["id"])
        snapshot = {row["id"]: row for row in (await self.jobs.sync("", False))["jobs"]}
        self.assertEqual(snapshot[waiting["id"]]["after"], initial["id"])
        self.assertFalse(snapshot[initial["id"]]["canQueue"])
        self.assertEqual(waiting["id"], (await self.jobs.start(self.next))["id"])
        for edit in (dict(id="another-request-0003"), dict(after=""), dict(after="invalid")):
            with self.assertRaises(Problem):
                await self.jobs.start(dict(self.next, **edit))
        self.assertEqual(self.sent, [("mobile0", "one")])
        self.release.set()
        await asyncio.gather(*list(self.jobs.tasks.values()))
        self.assertEqual(self.sent, [("mobile0", "one"), ("mobile0", "two")])
        self.assertEqual(self.jobs.details(waiting["id"])["state"], "done")
        self.assertEqual(len(self.jobs.live), 0)

    async def test_stopping_first_preserves_unsent_draft(self):
        await self.jobs.start(self.first)
        await self.jobs.start(self.next)
        self.jobs.stop(self.first["id"])
        await asyncio.gather(*list(self.jobs.tasks.values()))
        self.assertEqual(self.sent, [("mobile0", "one")])
        result = self.jobs.details(self.next["id"])
        self.assertTrue(result["recoverable"])
        self.assertEqual(result["prompt"], "two")

    async def test_stopping_waiter_cannot_cancel_first(self):
        await self.jobs.start(self.first)
        await self.jobs.start(self.next)
        self.jobs.stop(self.next["id"])
        await self.jobs.tasks[self.next["id"]]
        self.assertTrue(self.jobs.live[self.first["id"]]["canQueue"])
        self.release.set()
        await self.jobs.tasks[self.first["id"]]
        self.assertEqual(self.jobs.details(self.first["id"])["state"], "done")
        self.assertEqual(self.sent, [("mobile0", "one")])

    async def test_idle_message_recovered_and_copy_requires_explicit_request(self):
        async def idle(tid, text, event, **options):
            await event("session", tid)
            raise IdleDesktop()

        self.adapter.run = idle
        self.adapter.fork = AsyncMock(return_value="new-chat")
        uid = "upload-photo-1234567"
        (self.jobs.inbox / uid).write_bytes(b"sample")
        self.jobs.uploaded(uid, "memo.txt", 6)
        await self.jobs.start(dict(self.first, uploads=[uid]))
        await asyncio.gather(*list(self.jobs.tasks.values()))
        before = self.jobs.details(self.first["id"])
        self.assertEqual(before["reason"], "desktop_idle")
        self.assertEqual((await self.jobs.sync("", False))["jobs"][0]["reason"], "desktop_idle")
        self.assertTrue(before["recoverable"])
        self.assertEqual(before["recoverFiles"][0]["id"], uid)
        self.adapter.fork.assert_not_awaited()
        with self.assertRaises(Problem):
            await self.jobs.fork_draft("unknown")
        for _ in range(2):
            copy = await self.jobs.fork_draft(self.first["id"])
            self.assertEqual((copy["chat"], copy["state"], copy["prompt"]), ("new-chat", "draft", "one"))
        self.adapter.fork.assert_awaited_once_with("mobile0")
        self.assertEqual(self.jobs.details(self.first["id"])["chat"], "mobile0")
        self.assertFalse(self.jobs.live)

    async def test_history_invalidation_does_not_reload_the_entire_catalog(self):
        lib = self.service.lib
        data = await lib.chat("mobile0")
        lib.invalidate("mobile0")
        with patch.object(self.adapter, "list_library", side_effect=AssertionError("reloaded")):
            self.assertEqual(await lib.chat("mobile0"), data)
            await lib.history("mobile0")
        self.assertTrue(await lib.home())


class QueuePickup(unittest.IsolatedAsyncioTestCase):
    async def scenario(self, *, picked, active=False, earlier=False):
        adapter = CodexAdapter(Path.cwd())
        rpc = AsyncMock()
        rpc.shared = False
        rpc.queued_models = {}
        order = []

        async def call(method, params):
            order.append(method)
            if method == "thread/queue/add":
                rpc.client = params["clientUserMessageId"]
                return {"queuedSubmission": {"id": "ours"}}
            if method == "thread/turns/list":
                if "thread/queue/delete" in order or active and order.count(method) == 4:
                    return {
                        "data": [
                            dict(
                                id="turn",
                                status="completed",
                                completedAt=1,
                                items=[
                                    dict(type="userMessage", clientId=rpc.client),
                                    dict(type="agentMessage", phase="final_answer", text="delivered"),
                                ],
                            )
                        ]
                    }
                return {
                    "data": [
                        dict(
                            id="desktop", status="interrupted", completedAt=None if active else 1, items=[]
                        )
                    ]
                }
            if method == "thread/queue/list":
                return {"data": ([{"id": "previous"}] if earlier else []) + [{"id": "ours"}]}
            if method == "thread/queue/delete":
                self.assertEqual(params["queuedSubmissionId"], "ours")
                return {"deleted": not picked}
            if method == "thread/read":
                return {"thread": {}}
            self.fail(method)

        rpc.call.side_effect = call
        with (
            patch("codex_droid.codex_adapter._writer_held", return_value=True),
            patch("codex_droid.codex_adapter.asyncio.sleep", new=AsyncMock()),
            patch("codex_droid.codex_adapter.time") as clock,
        ):
            clock.monotonic.side_effect = [1, 10, 20, 30]
            result = await adapter._queued(rpc, "chat", [], "", AsyncMock(), settings=None)
            if active:
                self.assertNotIn("thread/queue/delete", order)
            self.assertEqual(result, ("chat", "delivered"))

    async def test_withdraw_only_the_stalled_message(self):
        with self.assertRaises(IdleDesktop):
            await self.scenario(picked=False)

    async def test_stalled_behind_an_earlier_message(self):
        with self.assertRaises(IdleDesktop):
            await self.scenario(picked=False, earlier=True)

    async def test_pickup_during_delete_cannot_trigger_resend(self):
        await self.scenario(picked=True)

    async def test_separate_active_writer_never_times_out_as_idle(self):
        await self.scenario(picked=True, active=True)
