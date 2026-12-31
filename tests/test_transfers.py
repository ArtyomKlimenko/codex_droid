import asyncio
import gzip
import hashlib
import io
import json
import logging
import os
import secrets
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import AsyncMock, Mock, patch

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
            self.assertLessEqual(len(content), int(res.headers.get("X-Droid-Block", BLOCK)))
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

    async def test_disconnected_download_closes_stream_without_a_second_response(self):
        source = self.root / "source.bin"
        source.write_bytes(b"content")
        stream = source.open("rb")
        self.addCleanup(stream.close)

        @contextmanager
        def attachment(tid, data):
            with stream:
                yield source.name, stream

        req = Mock(path="/v1/download", headers={})
        res = Mock(prepare=AsyncMock(), write=AsyncMock(side_effect=ConnectionResetError()))
        with (
            patch("codex_droid.server.json_body", return_value={"chat": "mobile0"}),
            patch.object(self.s, "attachment", attachment),
            patch("codex_droid.server.web.StreamResponse", return_value=res) as response,
            self.assertNoLogs(level=logging.WARNING),
        ):
            self.assertIs(await self.s.download(req), res)
        response.assert_called_once()
        res.write.assert_awaited_once_with(b"content")
        res.force_close.assert_called_once()
        self.assertTrue(stream.closed)

    async def test_mobile_image_download_matches_android_name_and_content_digest(self):
        tid = "mobile0"
        project = Path(self.s.lib.adapter.records[tid]["cwd"])
        name = "Карта sk-" + "a" * 27 + ".png"
        raw = b"\x89PNG\r\n\x1a\n" + secrets.token_bytes(BLOCK * 3)
        (project / name).write_bytes(raw)
        self.s.lib.adapter.history[tid] = [f"Codex · ![Карта]({name})"]
        row = (await self.call("thread", dict(chat=tid)))["messages"][0]
        (photo,) = row["images"]
        self.assertEqual(photo["name"], "Карта [redacted].png")
        sha = hashlib.sha256(f"{tid}\0{photo['name']}\0".encode())
        for pos in range(0, photo["size"], BLOCK):
            args = dict(chat=tid, file=photo["id"], photo=True, offset=pos)
            headers, part = await self.post("download", args)
            self.assertEqual(int(headers[TOTAL]), len(raw))
            self.assertEqual(part, raw[pos : pos + BLOCK])
            sha.update(part)
        self.assertEqual(sha.hexdigest()[:32], photo["id"])

    async def test_negotiate_blocks_and_replay_one_range(self):
        raw = secrets.token_bytes(6 * 1024**2)
        name = "six.bin"
        doc = self.s.lib.files("mobile0").save(name, io.BytesIO(raw))
        for size in (65536, 262144):
            self.headers["X-Droid-Block"] = str(size)
            transfer = await self.call("begin", dict(kind="upload"))
            self.assertEqual(transfer["block"], size)
            received = bytearray()
            sent = 0
            for pos in range(0, len(raw), size):
                part = raw[pos : pos + size]
                args = dict(chat="mobile0", file=doc.id, offset=pos)
                h, data = await self.post("download", args)
                self.assertEqual(int(h["X-Droid-Block"]), size)
                self.assertEqual(int(h[OFFSET]), pos)
                if pos == size:
                    h, retry = await self.post("download", args)
                    self.assertEqual(retry, data)
                received.extend(data)
                sent += 1
                await self.post("part", part, extra={ID: transfer["id"], OFFSET: str(pos)})
            self.assertLess(sent, 100)
            self.assertEqual(received, raw)
            data = dict(id=transfer["id"], size=len(raw), name=name, sha256=hashlib.sha256(raw).hexdigest())
            finished = await self.call("finish", data)
            self.assertEqual((self.s.jobs.inbox / finished["id"]).read_bytes(), raw)
        self.headers["X-Droid-Block"] = "9999999"
        self.assertEqual((await self.call("begin", dict(kind="json")))["block"], BLOCK)
        h, data = await self.post("download", dict(chat="mobile0", file=doc.id))
        self.assertEqual(len(data), BLOCK)

    async def test_compressed_packets_pin_negotiated_size(self):
        raw = secrets.token_hex(36000)
        self.headers["X-Droid-Block"] = str(65536)
        self.s.lib.adapter.history["mobile0"] = ["Codex · " + raw]
        # A JSON response larger than the agreed range, even after compression.
        original = self.s.lib.adapter.records["mobile0"]
        self.s.lib.adapter.records = {
            f"x{i}": dict(original, id=f"x{i}", title=secrets.token_hex(86)) for i in range(1200)
        }
        h, part = await self.post("home", {})
        self.assertEqual(len(part), 65536)
        self.assertEqual(int(h["X-Droid-Block"]), 65536)
        self.headers.pop("X-Droid-Block")
        for pos in range(65536, int(h[TOTAL]), 65536):
            headers, more = await self.post("packet", dict(id=h[ID], offset=pos))
            self.assertEqual(int(headers[OFFSET]), pos)
            part += more
        self.assertEqual(len(json.loads(gzip.decompress(part))["chats"]), 1200)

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

    async def test_idle_service_expires_parts_and_packets_but_keeps_live_uploads(self):
        with tempfile.TemporaryDirectory() as tmp, patch("codex_droid.server.SWEEP_INTERVAL", 0.02):
            service = make(Path(tmp))
            transfers = service.transfers
            async with TestClient(TestServer(service.app())):
                stale = transfers.start(self.device, "upload")["id"]
                active = transfers.start(self.device, "upload")["id"]
                leftover = transfers.root / "other.part"
                leftover.write_bytes(b"untouched")
                transfers.writes[stale].expires = 0
                transfers.reads["old"] = ("owner", 0, b"x", BLOCK)
                async with asyncio.timeout(1):
                    while stale in transfers.writes or transfers.reads:
                        await asyncio.sleep(0.01)
                self.assertFalse((transfers.root / (stale + ".part")).exists())
                transfers.write(self.device, active, 0, b"still active")
            self.assertFalse(transfers.writes)
            self.assertEqual(list(transfers.root.iterdir()), [leftover])

    async def test_one_unlink_failure_is_retried_and_does_not_block_cleanup(self):
        transfers = self.s.transfers
        first, second = [transfers.start(self.device, "json")["id"] for _ in range(2)]
        for entry in transfers.writes.values():
            entry.expires = 0
        unlink = Path.unlink

        def fail_one(path, **kwargs):
            if path.stem == first:
                raise PermissionError(str(path))
            unlink(path, **kwargs)

        with patch.object(Path, "unlink", fail_one), self.assertLogs(level=logging.WARNING) as logs:
            transfers.expire()
        self.assertIn("PermissionError", str(logs.output))
        self.assertNotIn(first, str(logs.output))
        self.assertNotIn(second, transfers.writes)
        self.assertIn(first, transfers.writes)
        transfers.expire()
        self.assertFalse(transfers.writes)
        self.assertFalse(list(transfers.root.iterdir()))

    async def test_bad_metadata_can_be_corrected_without_reuploading(self):
        raw = b"checked payload"
        meta = await self.stage(raw)
        bad_offset = "not-a-number"
        _, body = await self.post("part", raw, 400, {ID: meta["id"], OFFSET: bad_offset})
        self.assertNotIn(bad_offset.encode(), body)
        for invalid in ("g" * 64, " " * 64, [], None):
            await self.call("finish", dict(meta, sha256=invalid), 400)
        result = await self.call("finish", meta)
        self.assertEqual((self.s.jobs.inbox / result["id"]).read_bytes(), raw)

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
