"""Only disposable profiles, including a real archive, database, and interrupted uploads."""

import asyncio
import io
import os
import secrets
import subprocess
import sys
import tempfile
import time
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from codex_droid.maintenance import cleanup, inventory, remove_document, report
from codex_droid.wire import Transfers
from tests.fixture import make


class Storage(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        scope = patch.dict(os.environ)
        scope.start()
        self.addCleanup(scope.stop)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.service = make(self.root)
        self.jobs = self.service.jobs
        self.tid = "mobile0"
        self.lib = self.service.lib
        self.doc = self.lib.files(self.tid).save("fixture.txt", io.BytesIO(b"archive"))
        self.pic = self.lib.images(self.tid).save("photo.jpg", io.BytesIO(b"photo"))
        self.lib.adapter.history[self.tid] = ["Codex · visible\n[[DROID_FILE:fixture.txt]]"]
        self.old = int(time.time()) - 90000
        self.addAsyncCleanup(self.service.close, None)

    def upload(self, old=True):
        uid = secrets.token_hex(16)
        path = self.jobs.inbox / uid
        path.write_bytes(b"test")
        self.jobs.uploaded(uid, "test", 4)
        if old:
            self.jobs.db.execute("UPDATE upload SET ts=? WHERE id=?", (self.old, uid))
            self.jobs.db.commit()
            os.utime(path, (self.old, self.old))
        return path

    async def test_report_and_cleanup_keep_drafts_and_history(self):
        old, fresh = self.upload(), self.upload(False)
        part = self.root / "transfers" / (secrets.token_hex(16) + ".part")
        part.write_bytes(b"123")
        os.utime(part, (self.old, self.old))
        unknown = part.with_name("notes.part")
        unknown.write_text("keep")
        os.utime(unknown, (self.old, self.old))
        link = self.root / "incoming" / secrets.token_hex(16)
        link.symlink_to(unknown)
        stats = inventory(self.root)
        self.assertEqual(stats["files"], 7)
        self.assertEqual(stats["images"], 5)
        self.assertEqual(stats["incoming"], 8)
        self.assertEqual(stats["transfers"], 7)
        self.assertGreater(stats["databases"], 0)
        self.assertEqual(cleanup(self.root), 7)
        self.assertEqual(cleanup(self.root), 0)
        self.assertTrue(link.is_symlink() and unknown.exists() and fresh.exists())
        self.assertFalse(old.exists() or part.exists())
        self.assertEqual([x["id"] for x in (await self.lib.history(self.tid))["files"]], [self.doc.id])
        with self.lib.images(self.tid).open(self.pic.id) as (_, f):
            self.assertEqual(f.read(), b"photo")

    async def test_restart_discards_only_incomplete_bridge_transfers(self):
        unknown = self.root / "transfers" / "notes.part"
        unknown.write_text("keep")
        link = unknown.with_name(secrets.token_hex(16) + ".part")
        link.symlink_to(unknown)
        tmp = unknown.with_name(secrets.token_hex(16) + ".part")
        tmp.write_bytes(b"partial")
        Transfers(self.root)
        self.assertTrue(link.is_symlink())
        self.assertEqual(unknown.read_text(), "keep")
        self.assertFalse(tmp.exists())

    async def test_listing_uses_readable_names_and_rechecks_after_confirmation(self):
        doc = self.lib.files(self.tid).save("расчёты.txt", io.BytesIO(b"first"))
        with redirect_stdout(io.StringIO()) as listing:
            report(self.root, True)
        self.assertIn("расчёты.txt", listing.getvalue())
        path = self.lib.files(self.tid).directory / doc.id / doc.name

        def changed(prompt):
            path.write_bytes(b"replacement")
            return "DELETE " + doc.id

        with redirect_stdout(io.StringIO()), self.assertRaises(ValueError):
            remove_document(self.root, doc.id, changed)
        self.assertEqual(path.read_bytes(), b"replacement")

    async def test_active_job_and_refused_confirmation(self):
        old = self.upload()
        self.jobs.save(
            dict(
                id="test-active-job",
                state="run",
                started=self.old,
                chat=self.tid,
                recoverUploads=[old.name],
            )
        )
        self.assertEqual(cleanup(self.root), 0)
        self.assertTrue(old.exists())
        with redirect_stdout(io.StringIO()), self.assertRaises(ValueError):
            remove_document(self.root, self.doc.id, lambda _: "yes")
        with self.assertRaises(ValueError):
            remove_document(self.root, self.pic.id, lambda _: "DELETE " + self.pic.id)
        self.assertEqual(inventory(self.root)["files"], 7)

    async def test_explicit_delete_only_one_document(self):
        second = self.lib.files("mobile1").save("fixture.txt", io.BytesIO(b"other"))
        with redirect_stdout(io.StringIO()), self.assertRaises(ValueError):
            remove_document(self.root, self.doc.id, lambda _: "no")
        with redirect_stdout(io.StringIO()):
            self.assertEqual(remove_document(self.root, self.doc.id, lambda _: "DELETE " + self.doc.id), 7)
        page = await self.lib.history(self.tid)
        self.assertIn("visible", page["messages"][0]["text"])
        self.assertTrue(page["messages"][0]["missing"])
        self.assertEqual(self.lib.documents("mobile1")[0]["id"], second.id)
        self.assertEqual(inventory(self.root)["images"], 5)

    async def test_cli_lock_and_dry_run(self):
        import fcntl

        env = dict(os.environ, CODEX_DROID_HOME=str(self.root))
        cmd = [sys.executable, "-m", "codex_droid", "storage"]
        old = self.upload()
        with (self.root / "bridge.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            result = await asyncio.to_thread(
                subprocess.run, cmd, env=env, capture_output=True, text=True, check=True
            )
            self.assertIn("24 hours", result.stdout)
            self.assertNotIn("fixture.txt", result.stdout)
            locked = await asyncio.to_thread(
                subprocess.run, cmd + ["--clean"], env=env, capture_output=True, text=True
            )
            self.assertNotEqual(locked.returncode, 0)
            self.assertIn("Stop the bridge", locked.stderr)
        self.assertTrue(old.exists())
        denied = await asyncio.to_thread(
            subprocess.run,
            cmd + ["--delete-document", self.doc.id],
            env=env,
            input="DELETE " + self.doc.id + "\n",
            text=True,
            capture_output=True,
        )
        self.assertNotEqual(denied.returncode, 0)
        self.assertIn("interactive terminal", denied.stderr)
        self.assertEqual(inventory(self.root)["files"], 7)
