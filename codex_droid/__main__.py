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
import subprocess
import sys
from contextlib import contextmanager, suppress
from pathlib import Path

from aiohttp import web

from . import __version__
from .identity import certificate, fingerprint, identity, private_ip, tls_context
from .library import Library
from .pairing import Pairing
from .server import Service
from .storage import STATE, private_write

DEFAULT_PORT = 18765


@contextmanager
def lock():
    with (STATE / "bridge.lock").open("a") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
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
    host = options.host or previous.get("host")
    if not host:
        if not sys.stdin.isatty():
            raise ValueError("Specify --host with the PC's private IPv4 address.")
        choices = list(candidates())
        default = choices[0] if choices else "127.0.0.1"
        print("Pick this PC's LAN or private network IPv4 address. Use 127.0.0.1 for USB.")
        if choices:
            print("Detected:", ", ".join(choices))
        host = input(f"PC address [{default}] ").strip() or default
    port = options.port if options.port is not None else previous.get("port", DEFAULT_PORT)
    if not 1024 <= port <= 65535:
        raise ValueError("Choose a port between 1024 and 65535.")
    return private_ip(host), port


def show_code(pairing, cert):
    if not sys.stdout.isatty():
        raise ValueError("Pair from an interactive terminal. Do not send codes to logs.")
    print("Compare all five groups with Android before entering the code.")
    print("Fingerprint   ", fingerprint(cert))
    print("Pairing code  ", pairing.issue(), " (one use, 5 minutes)", flush=True)


def show_address(host, port):
    print(f"\nCodex Droid {__version__}   •   {host}:{port}", flush=True)


async def serve(host, port, workspace):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
        # A mistyped IP or busy port must not create a durable TLS identity.
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((host, port))
        await run_bridge(host, port, workspace, listener)


async def run_bridge(host, port, workspace, listener):
    if not workspace.is_dir():
        raise ValueError("Select an existing working directory with --workspace.")
    if not shutil.which("codex"):
        raise ValueError("Install Codex CLI, run 'codex login' and put 'codex' on PATH.")
    cert = identity(STATE, host)
    service = Service(STATE, Library(STATE, workspace=workspace))
    runner = web.AppRunner(
        service.app(), access_log=None, handler_cancellation=True, keepalive_timeout=25, shutdown_timeout=5
    )
    await runner.setup()
    try:
        site = web.SockSite(runner, listener, ssl_context=tls_context(STATE))
        await site.start()
        private_write(STATE / "listener.json", json.dumps(dict(host=host, port=port)))
        show_address(host, port)
        if not service.pairing.paired() and sys.stdout.isatty():
            show_code(service.pairing, cert)
        else:
            print("Run 'codex-droid pair' in another terminal for a new code.")
        print("Keep this process running. Press Ctrl+C to stop.", flush=True)
        stop = asyncio.Event()
        loop = asyncio.get_running_loop()
        for sig in (signal.SIGTERM, signal.SIGINT):
            loop.add_signal_handler(sig, stop.set)
        await stop.wait()
    finally:
        await runner.cleanup()


def main():
    parser = argparse.ArgumentParser(description="Personal HTTPS bridge to your local Codex CLI.")
    parser.add_argument(
        "command", nargs="?", choices=("serve", "pair", "unpair", "reset", "voice"), default="serve"
    )
    parser.add_argument("--version", action="version", version=__version__)
    parser.add_argument("--host", help="One private IPv4 address on this computer. Saved after startup.")
    parser.add_argument("--port", type=int, help=f"HTTPS port, initially {DEFAULT_PORT}.")
    parser.add_argument("--workspace", type=Path, default=Path.cwd(), help="Default project for new chats.")
    options = parser.parse_args()
    os.umask(0o077)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    try:
        STATE.mkdir(parents=True, mode=0o700, exist_ok=True)
        if STATE.stat().st_uid != os.getuid() or STATE.stat().st_mode & 0o077:
            raise ValueError("The state directory must be owned by this user with mode 0700.")
        if options.command == "voice":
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
        elif options.command == "pair":
            if not (STATE / "listener.json").exists():
                raise ValueError("Start codex-droid first.")
            info = json.loads((STATE / "listener.json").read_text())
            show_address(info["host"], info["port"])
            show_code(Pairing(), certificate(STATE))
        else:
            with lock():
                asyncio.run(serve(*destination(options), options.workspace.expanduser().resolve()))
    except (ValueError, OSError, EOFError) as err:
        parser.exit(1, f"codex-droid: {err}\n")
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
