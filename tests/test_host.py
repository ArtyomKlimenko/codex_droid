import io
import os
import secrets
import ssl
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp import ClientSession
from aiohttp.test_utils import TestServer
from cryptography.hazmat.primitives import serialization
from PIL import Image

from codex_droid.__main__ import show_code
from codex_droid.identity import fingerprint, identity, private_ip, tls_context
from codex_droid.pairing import Pairing
from codex_droid.projects import codex_folders
from codex_droid.server import preview
from codex_droid.storage import filename
from tests.fixture import make


class Desktop(unittest.TestCase):
    def test_allowed_interfaces(self):
        for addr in ["127.0.0.1", "10.0.0.10", "100.88.2.3", "172.30.0.1", "192.168.3.2"]:
            self.assertEqual(private_ip(addr), addr)
        for addr in ["0.0.0.0", "::", "localhost", "172.32.0.1", "100.128.0.1", "192.0.2.1", "invalid"]:
            with self.assertRaises(ValueError):
                private_ip(addr)

    def test_identity_reuse_and_separate_installs(self):
        with tempfile.TemporaryDirectory() as a, tempfile.TemporaryDirectory() as b:
            root = Path(a)
            cert = identity(root, "127.0.0.1")
            self.assertRegex(fingerprint(cert), r"^([0-9A-F]{4} ){4}[0-9A-F]{4}$")
            self.assertEqual(cert, identity(root, "127.0.0.1"))
            self.assertEqual((root / "identity.pem").stat().st_mode & 0o777, 0o600)
            self.assertNotEqual(cert, identity(Path(b), "127.0.0.1"))
            with self.assertRaises(ValueError):
                identity(root, "10.0.0.1")
            self.assertEqual(cert, identity(root, "127.0.0.1"))

    def test_no_pair_code_in_captured_logs(self):
        with tempfile.TemporaryDirectory() as tmp, patch("sys.stdout", new_callable=io.StringIO) as stdout:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                show_code(Pairing(root), identity(root, "127.0.0.1"))
            self.assertEqual(stdout.getvalue(), "")

    def test_preview_worker(self):
        with tempfile.TemporaryFile() as raw:
            Image.new("RGB", (720, 400), "navy").save(raw, "PNG")
            raw.seek(0)
            import base64

            photo = preview(raw, False)
            with Image.open(io.BytesIO(base64.b64decode(photo["jpeg"]))) as decoded:
                self.assertEqual(decoded.size, (360, 200))

    def test_unicode_names_stay_local(self):
        self.assertEqual(filename("notes\\daily/фото.jpg"), "фото.jpg")
        self.assertNotIn("/", filename("../../"))
        self.assertLess(len(filename("茶" * 300 + ".txt").encode()), 255)

    def test_folder_fallback_without_desktop(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"CODEX_HOME": tmp}):
            a, b = Path(tmp) / "source", Path(tmp) / "docs"
            folders = codex_folders(
                [dict(id="one", cwd=str(a)), dict(id="two", cwd=str(b)), dict(id="three", cwd=str(a))]
            )
            self.assertEqual([x.label for x in folders], ["source", "docs"])
            self.assertEqual([c["id"] for c in folders[0].chats], ["one", "three"])


class Transport(unittest.IsolatedAsyncioTestCase):
    async def test_fresh_tls_pairing_and_revocation(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {}):
            root = Path(tmp)
            cert = identity(root, "127.0.0.1")
            service = make(root)
            server = TestServer(service.app(), host="127.0.0.1")
            await server.start_server(ssl=tls_context(root))
            self.addAsyncCleanup(server.close)
            ctx = ssl.create_default_context(cadata=cert.public_bytes(serialization.Encoding.PEM).decode())
            token = secrets.token_hex(32)
            headers = {"Authorization": "Bearer " + token, "Accept-Language": "en"}
            async with ClientSession() as session:

                async def post(path, payload=None, with_token=True):
                    async with session.post(
                        server.make_url("/v1/" + path),
                        json=payload or {},
                        ssl=ctx,
                        headers=headers if with_token else {},
                    ) as r:
                        return r.status, await r.json()

                self.assertEqual((await post("home"))[0], 401)
                self.assertEqual(
                    (await post("pair", dict(secret=token, code=service.pairing.issue()), False))[0], 200
                )
                code, data = await post("home")
                self.assertEqual(code, 200)
                self.assertNotIn(str(root), str(data))
                self.assertEqual(
                    (await post("thread", {"chat": "missing"}))[1]["error"],
                    "Chat not found. Refresh projects.",
                )
                self.assertEqual((await post("unpair"))[0], 200)
                self.assertEqual((await post("home"))[0], 401)
