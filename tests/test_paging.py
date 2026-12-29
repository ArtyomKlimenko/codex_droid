"""Size-bounded chat lists. The legacy wire shape remains available without opt-in."""

import asyncio
import os
import secrets
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp.test_utils import TestClient, TestServer

from codex_droid.server import response
from tests.fixture import make


class ChatPaging(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        scope = patch.dict(os.environ)
        scope.start()
        self.addCleanup(scope.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.service = make(Path(tmp.name))
        self.lib = self.service.lib
        self.fake = self.lib.adapter
        self.app = TestClient(TestServer(self.service.app()))
        await self.app.start_server()
        self.addAsyncCleanup(self.app.close)
        secret = secrets.token_hex(32)
        self.assertTrue(self.service.pairing.enroll(self.service.pairing.issue(), secret))
        self.headers = {"Authorization": "Bearer " + secret}

    async def home(self, status=200, **args):
        async with self.app.post("/v1/home", json=args, headers=self.headers) as res:
            self.assertEqual(res.status, status)
            return await res.json()

    def populate(self, count):
        sample = self.fake.records["mobile0"]
        self.fake.records = {
            f"mobile{i}": dict(
                sample,
                id=f"mobile{i}",
                title="Заголовок 💬 " * 13 + f"Chat {i:05d}",
                active=i == count - 2,
                updated=100000 - i,
            )
            for i in range(count)
        }
        self.fake.history[f"mobile{count - 1}"] = ["Вы · last"]
        self.lib.invalidate("mobile0")

    async def test_sizes_and_search_last(self):
        for count in (206, 3000, 12000):
            self.populate(count)
            first = await self.home(pageSize=128)
            self.assertEqual(first["paging"], 1)
            self.assertEqual(first["total"], count)
            self.assertEqual(len(first["chats"]), 128)
            self.assertTrue(first["next"])
            self.assertEqual(sum(f["count"] for f in first["folders"]), count)
            self.assertLess(len(response(first).body), 256 * 1024)
            self.assertEqual(first["activeChats"][0]["id"], f"mobile{count - 2}")
            last = f"mobile{count - 1}"
            matching = await self.home(pageSize=128, query=f"CHAT {count - 1:05d}")
            self.assertEqual([c["id"] for c in matching["chats"]], [last])
            favorites = await self.home(pageSize=128, favorites=[last, last, "gone"])
            self.assertEqual([c["id"] for c in favorites["chats"]], [last])
            self.assertFalse((await self.home(pageSize=128, favorites=[]))["chats"])
            async with self.app.post("/v1/thread", json=dict(chat=last), headers=self.headers) as res:
                self.assertEqual((await res.json())["messages"][0]["text"], "last")
            page = first
            seen = []
            while True:
                self.assertLess(len(response(page).body), 256 * 1024)
                seen.extend(chat["id"] for chat in page["chats"])
                if not page["next"]:
                    break
                page = await self.home(pageSize=128, cursor=page["next"])
            self.assertEqual(len(seen), count)
            self.assertEqual(set(seen), set(self.fake.records))

    async def test_catalog_does_not_undo_model_selection(self):
        await self.lib.refresh()
        real = self.lib._catalog
        loop = asyncio.get_running_loop()
        selected = asyncio.Event()

        def delayed(*args):
            result = real(*args)

            def choose():
                self.lib.personal("mobile0", {"model": "chosen"})
                selected.set()

            loop.call_soon_threadsafe(choose)
            return result

        with patch.object(self.lib, "_catalog", delayed):
            await self.lib.home()
        await asyncio.wait_for(selected.wait(), 2)
        home = await self.lib.home()
        row = next(chat for chat in home["chats"] if chat["id"] == "mobile0")
        self.assertEqual(row["model"], "chosen")

    async def test_old_schema_and_stable_pages_across_refresh(self):
        old = await self.home()
        self.assertEqual(len(old["chats"]), 206)
        self.assertNotIn("paging", old)
        page = await self.home(pageSize=17)
        key = page["next"]
        self.fake.records["mobile150"]["updated"] = 10000000000
        self.lib.invalidate("mobile150")
        new = await self.home(pageSize=17)
        self.assertEqual(new["chats"][0]["id"], "mobile150")
        collected = page["chats"].copy()
        while page["next"]:
            page = await self.home(pageSize=17, cursor=page["next"])
            collected.extend(page["chats"])
        self.assertEqual(collected, old["chats"])
        replay = await self.home(pageSize=17, cursor=key)
        self.assertEqual(replay["chats"], collected[17:34])
        self.assertEqual(len(set(c["id"] for c in collected)), 206)

    async def test_folder_and_cursor_validation(self):
        first = await self.home(pageSize=20)
        folder = first["folders"][0]
        page = await self.home(pageSize=20, folder=folder["id"])
        self.assertEqual(page["total"], folder["count"])
        self.assertTrue(all(c["folder"] == folder["id"] for c in page["chats"]))
        await self.home(409, pageSize=20, cursor="expired")
        for size in (0, True, 201, "10"):
            await self.home(400, pageSize=size)
        await self.home(400, pageSize=20, favorites=[{}])
        await self.home(400, pageSize=20, query=[])
        await self.home(400, pageSize=20, query="x" * 1001)
        await asyncio.sleep(0)
