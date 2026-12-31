"""Opt-in smoke test using an actual Codex CLI, a fresh profile and a local SSE fixture."""

import asyncio
import json
import os
import tempfile
import unittest
from contextlib import asynccontextmanager
from pathlib import Path
from unittest.mock import patch

from aiohttp import web
from aiohttp.test_utils import TestServer

from codex_droid.codex_adapter import (
    CodexAdapter,
    ExternalTurn,
    RpcError,
    _connection,
    _resume,
    _writer_held,
)


@unittest.skipUnless(os.getenv("CODEX_DROID_TEST_CLI") == "1", "opt in with CODEX_DROID_TEST_CLI=1")
class CliIntegration(unittest.IsolatedAsyncioTestCase):
    @asynccontextmanager
    async def isolated(self, before_response=None):
        requests = []

        async def responses(request):
            requests.append(request.path)
            key = str(len(requests))
            if before_response is not None:
                await before_response(len(requests))
            response = {"id": "resp_" + key, "object": "response", "status": "in_progress", "output": []}
            answer = {
                "id": "msg_" + key,
                "type": "message",
                "role": "assistant",
                "status": "completed",
                "phase": "final_answer",
                "content": [{"type": "output_text", "text": "Local reply " + key}],
            }
            events = [
                {"type": "response.created", "response": response},
                {
                    "type": "response.output_item.added",
                    "output_index": 0,
                    "item": dict(answer, content=[], status="in_progress"),
                },
                {"type": "response.output_item.done", "output_index": 0, "item": answer},
                {
                    "type": "response.completed",
                    "response": dict(response, status="completed", output=[answer]),
                },
            ]
            return web.Response(
                text="".join(f"data: {json.dumps(e)}\n\n" for e in events), content_type="text/event-stream"
            )

        app = web.Application()
        app.router.add_post("/v1/responses", responses)
        async with TestServer(app) as local, asyncio.timeout(45):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                home = root / ".codex"
                home.mkdir()
                work = root / "work"
                work.mkdir()
                (home / "config.toml").write_text(f"""
model_provider = "fixture"
model = "gpt-5"
sandbox_mode = "read-only"
approval_policy = "never"
[model_providers.fixture]
name = "Local fixture"
base_url = "{local.make_url("/v1")}"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0
""")
                env = dict(
                    HOME=str(root),
                    CODEX_HOME=str(home),
                    PATH=os.environ["PATH"],
                    HTTP_PROXY="http://127.0.0.1:9",
                    HTTPS_PROXY="http://127.0.0.1:9",
                    NO_PROXY="localhost,127.0.0.1",
                )
                with patch.dict(os.environ, env, clear=True):
                    yield CodexAdapter(work), requests

    async def test_real_app_server(self):
        async with self.isolated() as (adapter, requests):

            async def event(kind, data):
                if kind == "control":
                    self.fail("Unexpected approval in the read-only fixture")

            self.assertEqual(await adapter.list_chats(), [])
            tid, result = await adapter.run(None, "First message", event, context="Test scope only.")
            self.assertEqual(result, "Local reply 1")
            self.assertIn(tid, [c["id"] for c in await adapter.list_chats(details=True)])
            second, result = await adapter.run(tid, "Second message", event)
            self.assertEqual(second, tid)
            self.assertEqual(result, "Local reply 2")
            messages, cursor = await adapter.history_page(tid)
            self.assertIsNone(cursor)
            self.assertIn("First message", "\n".join(messages))
            self.assertIn("Local reply 2", "\n".join(messages))
            self.assertEqual(requests, ["/v1/responses"] * 2)

    async def test_full_access_survives_reopening_a_new_chat(self):
        async with self.isolated() as (adapter, _):

            async def event(kind, data):
                if kind == "control":
                    self.fail("Unexpected approval in the full access fixture")

            default_id, _ = await adapter.run(None, "Default access", event)
            full_id, _ = await adapter.run(None, "Full access", event, full_access=True)
            async with _connection(adapter.cwd.parent) as rpc:
                default = await _resume(rpc, default_id)
                self.assertEqual(default["sandbox"]["type"], "readOnly")
                full = await _resume(rpc, full_id)
                self.assertEqual(full["sandbox"]["type"], "dangerFullAccess")
                self.assertEqual(full["approvalPolicy"], default["approvalPolicy"])

    async def two_owners(self, scenario):
        release = asyncio.Event()
        first, queued, picked, second, finish = (asyncio.Event() for _ in range(5))

        async def hold(index):
            if index == 1:
                first.set()
                await release.wait()
            elif index == 2:
                second.set()
                if scenario in ("picked", "lost"):
                    await finish.wait()

        async def event(kind, value):
            if kind == "progress":
                queued.set()
            if kind == "turn_id":
                picked.set()

        phone = None
        async with self.isolated(hold) as (adapter, requests):
            try:
                async with _connection(adapter.cwd) as desktop:
                    opened = await desktop.call("thread/start", {"cwd": str(adapter.cwd)})
                    tid = opened["thread"]["id"]
                    await desktop.call(
                        "turn/start",
                        {
                            "threadId": tid,
                            "input": [{"type": "text", "text": "Desktop first", "text_elements": []}],
                        },
                    )
                    await asyncio.wait_for(first.wait(), 10)
                    self.assertTrue(_writer_held(tid))
                    phone = asyncio.create_task(adapter.run(tid, "Queued from phone", event))
                    await asyncio.wait_for(queued.wait(), 8)
                    if phone.done():
                        self.fail(f"Queue finished prematurely: {await phone}")
                    self.assertTrue(queued.is_set())
                    if scenario == "cancel":
                        phone.cancel()
                        with self.assertRaises(asyncio.CancelledError):
                            await phone
                        remaining = await desktop.call("thread/queue/list", {"threadId": tid, "limit": 100})
                        self.assertEqual(remaining["data"], [])
                        release.set()
                        self.assertEqual(len(requests), 1)
                        return
                    if scenario == "exit":
                        desktop.process.terminate()
                        await asyncio.wait_for(desktop.process.wait(), 5)
                    else:
                        release.set()
                        await asyncio.wait_for(second.wait(), 12)
                        if scenario == "lost":
                            await asyncio.wait_for(picked.wait(), 10)
                            desktop.process.kill()
                            await desktop.process.wait()
                            finish.set()
                            with self.assertRaises(RpcError):
                                await asyncio.wait_for(phone, 12)
                            self.assertEqual(len(requests), 2)
                            return
                        if scenario == "picked":
                            await asyncio.wait_for(picked.wait(), 10)
                            phone.cancel()
                            with self.assertRaises(ExternalTurn):
                                await phone
                            finish.set()
                            self.assertEqual(len(requests), 2)
                            return
                        self.assertEqual(await asyncio.wait_for(phone, 10), (tid, "Local reply 2"))
                if scenario == "exit":
                    release.set()
                    self.assertEqual(await asyncio.wait_for(phone, 16), (tid, "Local reply 2"))
                self.assertEqual(len(requests), 2)
                messages, _ = await adapter.history_page(tid)
                self.assertEqual("\n".join(messages).count("Queued from phone"), 1)
            finally:
                release.set()
                finish.set()
                if phone is not None:
                    if not phone.done():
                        phone.cancel()
                    await asyncio.gather(phone, return_exceptions=True)

    async def test_cancel_before_pickup(self):
        await self.two_owners("cancel")

    async def test_queue_when_owner_exits(self):
        await self.two_owners("exit")

    async def test_queue_result(self):
        await self.two_owners("result")

    async def test_cancel_after_pickup(self):
        await self.two_owners("picked")

    async def test_owner_lost_after_pickup_never_replays(self):
        await self.two_owners("lost")
