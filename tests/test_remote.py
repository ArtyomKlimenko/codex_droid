"""Private listeners, Tailscale, and the optional customer-owned TCP relay."""

import asyncio
import json
import os
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aiohttp import ClientSession, web
from cryptography import x509
from cryptography.hazmat.primitives import serialization

from codex_droid.__main__ import destination
from codex_droid.identity import certificate, identity, route_certificate, tls_context
from codex_droid.remote import Route, probe, ssh_command, tailscale_address
from tests.fixture import make


class Remote(unittest.TestCase):
    def test_routes(self):
        for endpoint in ("vps.example.org:19443", "https://198.51.100.2:443", "127.0.0.1:8765"):
            route = Route.relay(endpoint, 18765)
            self.assertEqual(route.host, "127.0.0.1")
            self.assertEqual(route.port, 18765)
            self.assertEqual(route.address, "https://" + endpoint.removeprefix("https://"))
            self.assertEqual(Route.load(route.settings()), route)
        local = Route.load(dict(host="192.168.3.8", port=18765))
        self.assertEqual(local.address, "192.168.3.8:18765")
        self.assertFalse(local.remote)
        for endpoint in (
            "",
            "user@example.com:8001",
            "bad:12345",
            "a.b:2",
            "0.0.0.0:4444",
            "example.com:1234/path",
            "example.com:02000",
            "example.org:65536",
            "example.org:1234?test",
            "http://example.org:7777",
            "example.org:1234#test",
            "a..b.de:9443",
            "-x.org:8443",
            "001.1.1.1:8080",
            "256.1.1.1:8080",
            "192.0.2.1:3000:ui",
            "http://localhost",
            "10.0.0.1",
            "x.example:8443\nmore",
        ):
            with self.subTest(endpoint=endpoint), self.assertRaises(ValueError):
                Route.relay(endpoint, 18765)
        with self.assertRaises(ValueError):
            Route.local("198.51.100.8", 18765)
        with self.assertRaises(ValueError):
            Route.load(dict(host="10.0.0.1", port=18765, relay="example.org:19443"))

    def test_ssh_arguments_are_scoped_to_loopback(self):
        argv = ssh_command("droid@relay.example.org", 19765, 18765)
        self.assertEqual(argv[-1], "droid@relay.example.org")
        self.assertEqual(argv[argv.index("-R") + 1], "127.0.0.1:19765:127.0.0.1:18765")
        for setting in (
            "ExitOnForwardFailure=yes",
            "StrictHostKeyChecking=yes",
            "BatchMode=yes",
            "ForwardAgent=no",
        ):
            self.assertIn(setting, argv)
        for bad in ("", "-N", "user@host -v", "user@host:2222", "host/other", "host\n"):
            with self.assertRaises(ValueError):
                ssh_command(bad, 19765, 18765)
        for bad in (-1, 21, 65536, True):
            with self.assertRaises(ValueError):
                ssh_command("vps", bad, 18765)

    def test_secondary_lan_is_explicit_and_never_opens_a_public_pc_listener(self):
        private = "192.168.3.8"
        second = Route.relay("remote.example.org:19443", 18765, also_lan=private)
        self.assertEqual(second.private_route(), Route.local(private, 18765))
        self.assertEqual(Route.load(second.settings()), second)
        with self.assertRaises(ValueError):
            Route.relay("remote.example.org:19443", 18765).private_route()
        for bad in (True, "0.0.0.0", "127.0.0.1", "198.51.100.8", "::", ""):
            with self.assertRaises(ValueError):
                Route.relay("remote.example.org:19443", 18765, also_lan=bad)

    def test_listener_options_do_not_restart_a_saved_relay_implicitly(self):
        from types import SimpleNamespace

        with tempfile.TemporaryDirectory() as d, patch("codex_droid.__main__.STATE", Path(d)):
            config = Path(d) / "listener.json"
            args = SimpleNamespace(host=None, port=None, tailscale=False, relay=None, also_lan=None)
            private = Route.local("192.168.3.8", 19600)
            config.write_text(json.dumps(private.settings()))
            self.assertEqual(destination(args), private)
            config.write_text(json.dumps(Route.relay("remote.example.org:19443", 19600).settings()))
            with self.assertRaisesRegex(ValueError, "--relay"):
                destination(args)
            args.host = private.host
            self.assertEqual(destination(args), private)
            config.write_text("[]")
            with self.assertRaisesRegex(ValueError, "configuration"):
                destination(args)

    def test_tailscale_is_explicit_and_never_uses_an_unrelated_network(self):
        def output(state="Running", addr="100.100.12.37"):
            return json.dumps(dict(BackendState=state, TailscaleIPs=[addr, "fd00::1"]))

        with patch("codex_droid.remote.subprocess.check_output", return_value=output()) as call:
            self.assertEqual(tailscale_address(), "100.100.12.37")
            self.assertEqual(call.call_args.args[0], ["tailscale", "status", "--json"])
        nested = json.dumps(dict(BackendState="Running", Self=dict(TailscaleIPs=["fd00::1", "100.65.0.2"])))
        with patch("codex_droid.remote.subprocess.check_output", return_value=nested):
            self.assertEqual(tailscale_address(), "100.65.0.2")
        for bad in (
            output("Stopped"),
            output("NeedsLogin"),
            output(addr="192.168.1.2"),
            output(addr="0.0.0.0"),
            "{}",
            "not JSON",
            json.dumps(dict(BackendState="Running", Self=[])),
            json.dumps(dict(BackendState="Running", Self="unavailable")),
        ):
            with (
                patch("codex_droid.remote.subprocess.check_output", return_value=bad),
                self.assertRaises(ValueError),
            ):
                tailscale_address()
        for error in (FileNotFoundError(), subprocess.TimeoutExpired("tailscale", 5)):
            with (
                patch("codex_droid.remote.subprocess.check_output", side_effect=error),
                self.assertRaises(ValueError),
            ):
                tailscale_address()

    def test_private_identity_survives_switches(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            original = identity(root, "192.168.1.4")
            raw = (root / "identity.pem").read_bytes()
            for name in ("droid.example.org", "100.96.5.4", "192.168.1.27", "192.168.1.4"):
                cert = route_certificate(root, name)
                self.assertEqual(cert, route_certificate(root, name))
                self.assertEqual(cert.public_key().public_numbers(), original.public_key().public_numbers())
                names = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
                self.assertEqual([str(item.value) for item in names], [name])
                self.assertEqual(certificate(root), original)
                self.assertEqual((root / "identity.pem").read_bytes(), raw)
                for f in (root / "routes").glob("*"):
                    self.assertNotIn(b"PRIVATE KEY", f.read_bytes())
            self.assertEqual(route_certificate(root, "192.168.1.4"), original)

    def test_check_does_not_replace_a_missing_or_mismatched_pin(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            primary = identity(root, "127.0.0.1")
            name = "droid.example.org"
            with self.assertRaises(ValueError):
                route_certificate(root, name, create=False)
            route_certificate(root, name)
            (saved,) = (root / "routes").glob("*.crt")
            for content in (primary.public_bytes(serialization.Encoding.PEM), b"broken"):
                saved.write_bytes(content)
                with self.assertRaises(ValueError):
                    route_certificate(root, name, create=False)
                self.assertEqual(saved.read_bytes(), content)
                new = route_certificate(root, name)
                self.assertNotEqual(new, primary)
                self.assertEqual(new.public_key(), primary.public_key())
                self.assertEqual(route_certificate(root, name, create=False), new)


class RelayTransport(unittest.IsolatedAsyncioTestCase):
    async def test_real_bridge_listener_migration_and_lan_check(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            # A local executable placeholder only satisfies the startup check.
            # No chat, external CLI call or model is needed for either TLS probe.
            (root / "codex").symlink_to(sys.executable)
            env = dict(
                os.environ, CODEX_HOME=d, CODEX_DROID_HOME=d, PATH=d + os.pathsep + os.environ["PATH"]
            )
            with socket.socket() as test:
                try:
                    test.bind(("127.0.0.2", 0))
                except OSError:
                    self.skipTest("additional loopback IP not available")
                port = test.getsockname()[1]
            old = identity(root, "127.0.0.2")
            address = "127.0.0.1:" + str(port)
            cli = [sys.executable, "-m", "codex_droid"]
            bridge = await asyncio.create_subprocess_exec(
                *cli,
                "--relay",
                address,
                "--port",
                str(port),
                "--also-lan",
                "127.0.0.2",
                "--workspace",
                d,
                env=env,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            try:
                startup = await asyncio.wait_for(bridge.stdout.readuntil(b"Press Ctrl+C to stop."), 10)
                self.assertNotIn(b"Pairing code", startup)
                route = Route.load(json.loads((root / "listener.json").read_text()))
                self.assertEqual(route_certificate(root, route.lan, create=False), old)
                self.assertEqual(
                    route_certificate(root, route.name, create=False).public_key(), old.public_key()
                )
                for args in (["check"], ["check", "--lan"]):
                    check = await asyncio.create_subprocess_exec(
                        *cli, *args, env=env, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE
                    )
                    result, error = await asyncio.wait_for(check.communicate(), 10)
                    self.assertEqual(check.returncode, 0, error)
                    self.assertIn(b"TLS verified", result)
            finally:
                if bridge.returncode is None:
                    bridge.terminate()
                await asyncio.wait_for(bridge.communicate(), 10)
            self.assertEqual(bridge.returncode, 0)

    async def test_real_tls_pairing_through_a_byte_only_relay(self):
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ):
            root = Path(d)
            identity(root, "192.168.1.4")
            cert = route_certificate(root, "127.0.0.1")
            service = make(root)
            runner = web.AppRunner(service.app(), access_log=None)
            await runner.setup()
            site = web.TCPSite(runner, "127.0.0.1", 0, ssl_context=tls_context(root, "127.0.0.1"))
            await site.start()
            port = runner.addresses[0][1]
            wire = bytearray()

            async def tunnel(reader, writer):
                upstream, out = await asyncio.open_connection("127.0.0.1", port)

                async def forward(src, dst):
                    try:
                        while data := await src.read(65536):
                            wire.extend(data)
                            dst.write(data)
                            await dst.drain()
                    finally:
                        dst.close()

                await asyncio.gather(
                    forward(reader, out), forward(upstream, writer), return_exceptions=True
                )

            relay = await asyncio.start_server(tunnel, "127.0.0.1", 0)
            address = Route.relay("127.0.0.1:" + str(relay.sockets[0].getsockname()[1]), port)
            try:
                await probe(address, cert)
                token = secrets.token_hex(32)
                headers = {"Authorization": "Bearer " + token}
                ctx = ssl.create_default_context(
                    cadata=cert.public_bytes(serialization.Encoding.PEM).decode()
                )
                async with ClientSession() as session:

                    async def post(path, payload, h=None):
                        async with session.post(
                            address.address + "/v1/" + path, json=payload, headers=h, ssl=ctx
                        ) as r:
                            return r.status, await r.json()

                    self.assertEqual((await post("home", {}))[0], 401)
                    code = service.pairing.issue()
                    self.assertEqual((await post("pair", dict(secret=token, code=code)))[0], 200)
                    self.assertEqual((await post("home", dict(pageSize=128), headers))[1]["total"], 206)
                    self.assertEqual((await post("unpair", {}, headers))[0], 200)
                    self.assertEqual((await post("home", {}, headers))[0], 401)
                self.assertNotIn(token.encode(), wire)
                self.assertNotIn(b"POST /v1/", wire)
                self.assertNotIn(code.encode(), wire)
                # The deliberately aborted TLS negotiation resets the incoming socket.
                # Debug mode reports that expected reset to the server's exception handler.
                loop = asyncio.get_running_loop()
                previous = loop.get_exception_handler()

                def expected_reset(loop, context):
                    if context.get(
                        "message"
                    ) == "Error on transport creation for incoming connection" and isinstance(
                        context.get("exception"), (ConnectionResetError, ssl.SSLError)
                    ):
                        return
                    (previous(loop, context) if previous else loop.default_exception_handler(context))

                loop.set_exception_handler(expected_reset)
                try:
                    with (
                        tempfile.TemporaryDirectory() as other,
                        self.assertRaises((ValueError, ssl.SSLError)),
                    ):
                        await probe(address, identity(Path(other), "127.0.0.1"))
                    await asyncio.sleep(0.05)
                finally:
                    loop.set_exception_handler(previous)
            finally:
                relay.close()
                await relay.wait_closed()
                await runner.cleanup()
