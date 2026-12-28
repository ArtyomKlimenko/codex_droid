import asyncio
import gzip
import hashlib
import json
import os
import secrets
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp.test_utils import TestClient, TestServer

from codex_droid.wire import BLOCK, ENCODING, ID, MOBILE, OFFSET, TOTAL
from tests.fixture import make


class MobileTransfers(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        env = patch.dict(os.environ, clear=False)
        env.start()
        self.addCleanup(env.stop)
        state = tempfile.TemporaryDirectory()
        self.addCleanup(state.cleanup)
        self.root = Path(state.name)
        self.s = make(self.root)
        self.client = TestClient(TestServer(self.s.app()))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.device = secrets.token_hex(32)
        self.assertTrue(self.s.pairing.enroll(self.s.pairing.issue(), self.device))
        self.headers = {"Authorization": "Bearer " + self.device, MOBILE: "1"}

    async def post(self, op, body, status=200, extra=None):
        data = {"json": body} if isinstance(body, dict) else {"data": body}
        async with self.client.post("/v1/" + op, headers={**self.headers, **(extra or {})}, **data) as res:
            content = await res.read()
            self.assertEqual(res.status, status, op)
            self.assertLessEqual(len(content), BLOCK)
            return res.headers, content

    async def call(self, op, payload, status=200):
        h, body = await self.post(op, payload, status)
        if h.get(ENCODING) == "gzip":
            n = int(h[TOTAL])
            for i in range(BLOCK, n, BLOCK):
                reply, part = await self.post("packet", dict(id=h[ID], offset=i))
                self.assertEqual(int(reply[OFFSET]), i)
                body += part
            self.assertEqual(len(body), n)
            body = gzip.decompress(body)
        return json.loads(body)

    async def stage(self, raw, kind="upload", skip=None):
        meta = await self.call("begin", dict(kind=kind))
        self.assertEqual(meta["block"], BLOCK)
        key = meta["id"]

        async def send(pos):
            await self.post("part", raw[pos : pos + BLOCK], extra={ID: key, OFFSET: str(pos)})

        positions = list(range(0, len(raw), BLOCK))
        await asyncio.gather(*(send(i) for i in reversed(positions) if i != skip))
        if skip is None:
            await send(positions[-1])
        return dict(id=key, size=len(raw), name="Список.txt", sha256=hashlib.sha256(raw).hexdigest())

    async def test_segmented_file_and_download(self):
        raw = secrets.token_bytes(4 * BLOCK + 615)
        finished = await self.call("finish", await self.stage(raw))
        self.assertEqual((self.s.jobs.inbox / finished["id"]).read_bytes(), raw)
        await self.call("home", {})
        with (self.s.jobs.inbox / finished["id"]).open("rb") as f:
            saved = self.s.lib.files("mobile0").save("Файл.bin", f)
        result = bytearray()
        for pos in range(0, len(raw), BLOCK):
            h, part = await self.post("download", dict(chat="mobile0", file=saved.id, offset=pos))
            self.assertEqual(int(h[TOTAL]), len(raw))
            self.assertEqual(int(h[OFFSET]), pos)
            result.extend(part)
        self.assertEqual(bytes(result), raw)
        self.assertEqual(saved.id, hashlib.sha256(("mobile0\0Файл.bin\0").encode() + raw).hexdigest()[:32])
        await self.post("download", dict(chat="mobile0", file=saved.id, offset=3), 400)

    async def test_voice_parts_are_removed(self):
        raw = secrets.token_bytes(3 * BLOCK + 17)

        async def transcribe(tmp):
            self.assertEqual(tmp.read_bytes(), raw)
            return "Голос"

        with patch("codex_droid.server.transcribe", transcribe):
            result = await self.call("finish", await self.stage(raw, "voice"))
            self.assertEqual(result["text"], "Голос")
        self.assertFalse(list(self.s.transfers.root.iterdir()))

    async def test_missing_and_invalid_blocks(self):
        sample = secrets.token_bytes(3 * BLOCK)
        meta = await self.stage(sample, skip=BLOCK)
        await self.call("finish", meta, 409)
        await self.post("part", b"x", 400, {ID: meta["id"], OFFSET: "-1"})
        await self.post("part", sample, 400, {ID: meta["id"], OFFSET: "0"})
        await self.call("abort", dict(id=meta["id"]))
        bad = await self.stage(sample)
        bad["sha256"] = "0" * 64
        await self.call("finish", bad, 409)
        self.assertFalse(list(self.s.transfers.root.iterdir()))

    async def test_large_json_both_directions(self):
        text = secrets.token_hex(32000)
        payload = dict(id=secrets.token_hex(16), text=text, chat="mobile2")
        packet = await self.stage(json.dumps(payload).encode(), "json")
        _, body = await self.post("start", packet, extra={"X-Droid-Packed": "1"})
        job = json.loads(body)
        await asyncio.wait_for(self.s.jobs.tasks[job["id"]], 5)
        full = await self.call("job", dict(id=job["id"]))
        self.assertEqual(full["prompt"], text)
        self.assertNotIn("prompt", (await self.call("sync", {}))["jobs"][0])
        self.assertTrue(self.s.transfers.reads)

    async def test_another_device_cannot_resume(self):
        item = await self.stage(b"aaa")
        key = secrets.token_hex(32)
        self.assertTrue(self.s.pairing.enroll(self.s.pairing.issue(), key))
        self.headers["Authorization"] = "Bearer " + key
        await self.call("finish", item, 409)
        await self.call("abort", item, 409)
        self.s.transfers.expire(close=True)
        self.assertFalse(list(self.s.transfers.root.iterdir()))
