"""Opt-in smoke test using an actual Codex CLI, a fresh profile and a local SSE fixture."""

import asyncio
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp import web
from aiohttp.test_utils import TestServer

from codex_droid.codex_adapter import CodexAdapter


@unittest.skipUnless(os.getenv("CODEX_DROID_TEST_CLI") == "1", "opt in with CODEX_DROID_TEST_CLI=1")
class CliIntegration(unittest.IsolatedAsyncioTestCase):
    async def test_real_app_server(self):
        requests = []

        async def responses(request):
            requests.append(request.path)
            key = str(len(requests))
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
                    adapter = CodexAdapter(work)

                    async def event(kind, data):
                        if kind == "control":
                            self.fail("Unexpected approval in the read-only fixture")

                    self.assertEqual(await adapter.list_chats(), [])
                    tid, result = await adapter.run(
                        None, "First message", event, context="Test scope only."
                    )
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
