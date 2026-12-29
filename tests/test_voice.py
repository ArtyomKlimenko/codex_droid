"""Decoder compatibility, isolated worker failures and opt-in real M4A integration."""

import asyncio
import logging
import os
import secrets
import tempfile
import tomllib
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

from aiohttp.test_utils import TestClient, TestServer

from codex_droid import voice
from codex_droid.lang import language
from tests.fixture import make

ROOT = Path(__file__).resolve().parents[1]


class Voice(unittest.IsolatedAsyncioTestCase):
    def test_pipx_matches_extra(self):
        packages = tomllib.loads((ROOT / "pyproject.toml").read_text())["project"]["optional-dependencies"][
            "voice"
        ]
        for package in packages:
            self.assertIn("==", package)
            self.assertIn(package, voice.INSTALL)
        for doc in ("README.ru.md", "docs/SETUP.md"):
            self.assertIn(voice.INSTALL, (ROOT / doc).read_text())

    async def test_missing_dependencies(self):
        with patch("importlib.util.find_spec", return_value=None):
            with self.assertRaisesRegex(RuntimeError, "codex-droid voice"):
                await voice.transcribe("absent")

    async def test_decoder_failure_is_actionable_and_private(self):
        process = AsyncMock(returncode=12)
        process.communicate.return_value = (b"secret transcript in unexpected output", b"")
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in ("model.bin", "tokenizer.json", "config.json", "private.m4a"):
                (directory / name).touch()
            with (
                patch("importlib.util.find_spec", return_value=True),
                patch.object(voice, "model_directory", return_value=directory),
                patch("asyncio.create_subprocess_exec", return_value=process),
                self.assertLogs(level=logging.WARNING) as logs,
            ):
                for lang in ("en", "ru"):
                    token = language.set(lang)
                    try:
                        with self.assertRaisesRegex(RuntimeError, "M4A"):
                            await voice.transcribe(directory / "private.m4a")
                    finally:
                        language.reset(token)
            self.assertIn("decode", str(logs.output))
            self.assertNotIn("secret", str(logs.output))
            self.assertNotIn("private.m4a", str(logs.output))

    async def test_cancel_worker(self):
        process = AsyncMock(returncode=None)
        process.communicate.side_effect = asyncio.CancelledError
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in ("model.bin", "tokenizer.json", "config.json", "sample.m4a"):
                (directory / name).touch()
            with (
                patch("importlib.util.find_spec", return_value=True),
                patch.object(voice, "model_directory", return_value=directory),
                patch("asyncio.create_subprocess_exec", return_value=process),
                patch.object(process, "kill", new_callable=unittest.mock.Mock) as kill,
            ):
                with self.assertRaises(asyncio.CancelledError):
                    await voice.transcribe(directory / "sample.m4a")
                kill.assert_called_once()
                process.wait.assert_awaited_once()

    @unittest.skipUnless(os.getenv("CODEX_DROID_VOICE_TESTS"), "provide a directory with en.m4a and ru.m4a")
    async def test_real_m4a_endpoint(self):
        samples = Path(os.environ["CODEX_DROID_VOICE_TESTS"])
        await asyncio.to_thread(voice.check_decoder)
        with patch.dict(os.environ), tempfile.TemporaryDirectory() as tmp:
            service = make(Path(tmp))
            secret = secrets.token_hex(32)
            self.assertTrue(service.pairing.enroll(service.pairing.issue(), secret))
            headers = {"Authorization": "Bearer " + secret}
            async with TestClient(TestServer(service.app())) as client:
                for lang in ("en", "ru"):
                    os.environ["CODEX_DROID_VOICE_LANGUAGE"] = lang
                    raw = (samples / (lang + ".m4a")).read_bytes()
                    async with client.post("/v1/voice", headers=headers, data=raw) as response:
                        self.assertEqual(response.status, 200)
                        self.assertTrue((await response.json())["text"].strip())
                    self.assertFalse(list(service.transfers.root.glob("*.part")))
                async with client.post("/v1/voice", headers=headers, data=b"bad m4a") as response:
                    self.assertEqual(response.status, 400)
                    self.assertIn("M4A", (await response.json())["error"])
                self.assertFalse(list(service.transfers.root.glob("*.part")))
