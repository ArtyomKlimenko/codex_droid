"""Run from the directory in which new chats should start."""

import argparse
import asyncio
import fcntl
import json
import logging
import os
import shutil
import signal
import socket
import sqlite3
import subprocess
import sys
from contextlib import contextmanager, suppress
from dataclasses import replace
from pathlib import Path

from aiohttp import web

from . import __version__
from .identity import fingerprint, identity, private_ip, route_certificate, tls_context
from .library import Library
from .pairing import Pairing
from .remote import DEFAULT_FORWARD, Route, probe, ssh_command, tailscale_address, tunnel
from .server import Service
from .storage import STATE, private_write

DEFAULT_PORT = 18765


@contextmanager
def lock(*, maintenance=False):
    with (STATE / "bridge.lock").open("a") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            if maintenance:
                raise ValueError("Stop the bridge before changing stored files.") from None
            raise ValueError(
                "Bridge already running. Use 'codex-droid pair' to issue a new code."
            ) from None
        yield


def candidates():
    result = []
    if shutil.which("ip"):
        with suppress(Exception):
            devices = json.loads(
                subprocess.check_output(
                    ["ip", "-j", "-4", "address", "show", "up"], timeout=3, stderr=subprocess.DEVNULL
                )
            )
            for device in devices:
                for address in device.get("addr_info", []):
                    if address.get("scope") == "global":
                        result.append(address["local"])
    with suppress(OSError):
        result.extend(row[4][0] for row in socket.getaddrinfo(socket.gethostname(), 0, socket.AF_INET))
    for value in dict.fromkeys(result):
        if not value.startswith("127."):
            with suppress(ValueError):
                yield private_ip(value)


def destination(options):
    path = STATE / "listener.json"
    previous = json.loads(path.read_text()) if path.exists() else {}
    if not isinstance(previous, dict):
        raise ValueError(
            "Invalid listener configuration. Check listener.json in the bridge state directory."
        )
    port = options.port if options.port is not None else previous.get("port", DEFAULT_PORT)
    if options.relay is not None:
        return Route.relay(options.relay, port, also_lan=options.also_lan)
    if options.tailscale or (not options.host and previous.get("tailscale")):
        return Route.local(tailscale_address(), port, tailscale=True)
    if not options.host and "relay" in previous:
        raise ValueError(
            "To resume the VPS link, repeat your --relay command. For private access use --host or --tailscale."
        )
    host = options.host or previous.get("host")
    if not host:
        if not sys.stdin.isatty():
            raise ValueError("Specify --host with the PC's private IPv4 address.")
        choices = list(candidates())
        default = choices[0] if choices else "127.0.0.1"
        print("For access away from home, run codex-droid --tailscale or see codex-droid --help for a VPS.")
        print("Pick this PC's LAN or private network IPv4 address. Use 127.0.0.1 for USB.")
        if choices:
            print("Detected:", ", ".join(choices))
        host = input(f"PC address [{default}] ").strip() or default
    return Route.local(host, port)


def show_code(pairing, cert):
    if not sys.stdout.isatty():
        raise ValueError("Pair from an interactive terminal. Do not send codes to logs.")
    print("Compare all five groups with Android before entering the code.")
    print("Fingerprint   ", fingerprint(cert))
    print("Pairing code  ", pairing.issue(), " (one use, 5 minutes)", flush=True)


def show_address(route):
    print(f"\nCodex Droid {__version__}   •   Android   {route.address}", flush=True)
    if route.tailscale:
        print("Connect Tailscale on Android using the same private network.")
    if route.remote:
        print(f"PC listener   127.0.0.1:{route.port}    •    Forward TCP only. TLS ends on this PC.")
        if route.lan:
            print(
                f"Optional LAN  {route.private_route().address}    •    For a LAN code use 'codex-droid pair --lan'."
            )


async def serve(route, workspace, command=None):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        # A mistyped IP or busy port must not create a durable TLS identity.
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((private_ip(route.host), route.port))
        await run_bridge(route, workspace, listener, command)


async def run_bridge(route, workspace, listener, command):
    if not workspace.is_dir():
        raise ValueError("Select an existing working directory with --workspace.")
    if not shutil.which("codex"):
        raise ValueError("Install Codex CLI, run 'codex login' and put 'codex' on PATH.")
    if not (STATE / "identity.pem").exists():
        identity(STATE, route.host)
    cert = route_certificate(STATE, route.name)
    ctx = tls_context(STATE, route.name)
    service = Service(STATE, Library(STATE, workspace=workspace))
    runner = web.AppRunner(
        service.app(), access_log=None, handler_cancellation=True, keepalive_timeout=25, shutdown_timeout=5
    )
    await runner.setup()
    stop = asyncio.Event()
    forward = None
    try:
        site = web.SockSite(runner, listener, ssl_context=ctx)
        await site.start()
        if route.lan:
            # Keep the optional local path independent of DNS and the SSH child.
            # A missing Wi-Fi address at login must not block the remote path.
            route_certificate(STATE, route.lan)
            lan = web.TCPSite(runner, route.lan, route.port, ssl_context=tls_context(STATE, route.lan))
            try:
                await lan.start()
            except OSError as exc:
                await lan.stop()
                logging.warning(
                    "Additional LAN address unavailable (%s). Using loopback only. "
                    "Check the PC IP and restart if local access is needed.",
                    exc.errno,
                )
                route = replace(route, lan=None)
        private_write(STATE / "listener.json", json.dumps(route.settings()))
        show_address(route)
        if route.remote:
            if command:
                print("Starting the SSH link. Run 'codex-droid check' in another terminal to test it.")
                forward = asyncio.create_task(tunnel(command, stop))
            else:
                print("An external TCP tunnel is required. Run 'codex-droid check' to test it.")
        if not service.pairing.paired() and sys.stdout.isatty():
            show_code(service.pairing, cert)
        else:
            if service.pairing.paired():
                print("If the address changed, use More → Change PC address on your phone.")
            print("Run 'codex-droid pair' in another terminal for a new code.")
        print("Keep this process running. Press Ctrl+C to stop.", flush=True)
        loop = asyncio.get_running_loop()
        for sig in (signal.SIGTERM, signal.SIGINT):
            loop.add_signal_handler(sig, stop.set)
        if forward:
            forward.add_done_callback(lambda task: stop.set())
        await stop.wait()
    finally:
        stop.set()
        if forward:
            forward.cancel()
            await asyncio.gather(forward, return_exceptions=True)
        await runner.cleanup()
        if forward and not forward.cancelled():
            forward.result()  # Propagate a tunnel failure only after both listeners have closed.


def main():
    parser = argparse.ArgumentParser(description="Personal HTTPS bridge to your local Codex CLI.")
    parser.add_argument(
        "command",
        nargs="?",
        choices=("serve", "pair", "check", "unpair", "reset", "voice", "storage"),
        default="serve",
        help="Default: serve. Use check to verify the last Android address and its TLS identity.",
    )
    storage = parser.add_mutually_exclusive_group()
    storage.add_argument(
        "--clean", action="store_true", help="storage: remove expired uploads and old partial transfers."
    )
    storage.add_argument(
        "--documents", action="store_true", help="storage: include archived document names and IDs."
    )
    storage.add_argument(
        "--delete-document",
        metavar="ID",
        help="storage: permanently delete one document after confirmation.",
    )
    parser.add_argument("--version", action="version", version=__version__)
    network = parser.add_mutually_exclusive_group()
    network.add_argument("--host", help="One private IPv4 address on this computer. Saved after startup.")
    network.add_argument(
        "--tailscale",
        action="store_true",
        help="Use this PC's Tailscale IPv4. Connect your phone to the same tailnet.",
    )
    network.add_argument(
        "--relay",
        metavar="HOST:PORT",
        help="Advertise your own TLS pass-through endpoint, e.g. droid.example.org:19443. Bind to PC loopback by default.",
    )
    parser.add_argument(
        "--also-lan",
        metavar="IP",
        help="With --relay, also serve an explicit private PC address on the same local port.",
    )
    parser.add_argument(
        "--lan", action="store_true", help="Use the optional private listener for pair or check."
    )
    parser.add_argument(
        "--ssh",
        metavar="USER@VPS",
        help="With --relay, maintain a reverse SSH tunnel using a known host alias or user@host.",
    )
    parser.add_argument(
        "--forward-port", type=int, help=f"VPS loopback port used by --ssh, initially {DEFAULT_FORWARD}."
    )
    parser.add_argument("--port", type=int, help=f"HTTPS port, initially {DEFAULT_PORT}.")
    parser.add_argument("--workspace", type=Path, default=Path.cwd(), help="Default project for new chats.")
    options = parser.parse_args()
    if options.also_lan is not None and options.relay is None:
        parser.error("--also-lan requires --relay HOST:PORT.")
    if options.lan and options.command not in ("pair", "check"):
        parser.error("--lan is for pair and check only.")
    if options.command != "serve" and (
        options.host is not None
        or options.relay is not None
        or options.tailscale
        or options.port is not None
    ):
        parser.error("Use network options when starting the bridge.")
    if options.ssh is not None and options.relay is None:
        parser.error("--ssh requires --relay HOST:PORT.")
    if options.forward_port is not None and options.ssh is None:
        parser.error("--forward-port requires --ssh.")
    if options.command != "storage" and (
        options.clean or options.documents or options.delete_document is not None
    ):
        parser.error("Use these options with the storage command.")
    os.umask(0o077)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    try:
        STATE.mkdir(parents=True, mode=0o700, exist_ok=True)
        if STATE.stat().st_uid != os.getuid() or STATE.stat().st_mode & 0o077:
            raise ValueError("The state directory must be owned by this user with mode 0700.")
        if options.command == "storage":
            from .maintenance import cleanup, remove_document, report

            if options.clean or options.delete_document is not None:
                with lock(maintenance=True):
                    if options.clean:
                        removed = cleanup(STATE)
                    else:
                        if not sys.stdin.isatty():
                            raise ValueError("Use an interactive terminal to confirm deletion.")
                        removed = remove_document(STATE, options.delete_document, input)
                    print(f"Removed {removed:,} bytes.")
            report(STATE, options.documents)
        elif options.command == "voice":
            from .voice import install_model

            install_model()
        elif options.command == "unpair":
            Pairing().revoke()
            print("Access and pending codes revoked. Running turns continue.")
        elif options.command == "reset":
            with lock():
                Pairing().revoke()
                for name in ("identity.pem", "listener.json"):
                    (STATE / name).unlink(missing_ok=True)
                print("Pairing and TLS identity removed. Chats and files preserved.")
        elif options.command in ("pair", "check"):
            if not (STATE / "listener.json").exists():
                raise ValueError("Start codex-droid first.")
            route = Route.load(json.loads((STATE / "listener.json").read_text()))
            if options.lan:
                route = route.private_route()
            cert = route_certificate(STATE, route.name, create=False)
            show_address(route)
            if options.command == "pair":
                show_code(Pairing(), cert)
            else:
                try:
                    asyncio.run(probe(route, cert))
                except (ValueError, OSError) as exc:
                    raise ValueError(
                        "TLS check failed. Check the bridge, address, tunnel and certificate. "
                        f"({type(exc).__name__})"
                    ) from None
                print("TLS verified from this computer. Test the same address on Android with Wi-Fi off.")
        else:
            with lock():
                route = destination(options)
                command = None
                if options.ssh is not None:
                    if not shutil.which("ssh"):
                        raise ValueError("Install the OpenSSH client to use --ssh.")
                    port = DEFAULT_FORWARD if options.forward_port is None else options.forward_port
                    if port == route.android_port:
                        raise ValueError("Choose different VPS public and loopback ports.")
                    command = ssh_command(options.ssh, port, route.port)
                asyncio.run(serve(route, options.workspace.expanduser().resolve(), command))
    except (ValueError, OSError, EOFError, sqlite3.Error) as err:
        parser.exit(1, f"codex-droid: {err}\n")
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
