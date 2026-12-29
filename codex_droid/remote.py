"""An advertised Android address, distinct from the private socket on the PC."""

import asyncio
import contextlib
import json
import re
import ssl
import subprocess
from dataclasses import dataclass
from ipaddress import IPv4Address, IPv4Network

from cryptography.hazmat.primitives import serialization

from .identity import private_ip

DEFAULT_FORWARD = 19765
_TAILNET = IPv4Network("100.64.0.0/10")
_LABEL = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")


def port_number(value, *, public=False):
    if type(value) is not int or not (1024 <= value <= 65535 or public and value == 443):
        raise ValueError("Choose a port between 1024 and 65535" + (" or 443." if public else "."))
    return value


def relay_name(name):
    try:
        ip = IPv4Address(name)
    except ValueError:
        parts = name.split(".")
        if (
            len(name) <= 253
            and len(parts) >= 2
            and parts[-1].isalpha()
            and all(_LABEL.fullmatch(p) for p in parts)
        ):
            return name.lower()
    else:
        if int(ip) >> 24 not in (0, 255) and not (ip.is_multicast or ip.is_reserved or ip.is_link_local):
            return str(ip)
    raise ValueError("Use the relay's IPv4 address or full DNS name, without a path.")


@dataclass(frozen=True)
class Route:
    host: str
    port: int
    name: str
    android_port: int
    remote: bool = False
    tailscale: bool = False
    lan: str | None = None

    @classmethod
    def local(cls, host, port, *, tailscale=False):
        ip = private_ip(host)
        return cls(ip, port_number(port), ip, port, tailscale=tailscale)

    @classmethod
    def relay(cls, endpoint, port, *, also_lan=None):
        name, _, number = endpoint.removeprefix("https://").partition(":")
        if not re.fullmatch(r"[1-9][0-9]{2,4}", number):
            raise ValueError("Specify the relay and its public TLS port, e.g. droid.example.org:19443.")
        if also_lan is not None:
            if not isinstance(also_lan, str) or private_ip(also_lan) == "127.0.0.1":
                raise ValueError("Choose a second, private IPv4 address on the PC.")
        return cls(
            "127.0.0.1",
            port_number(port),
            relay_name(name),
            port_number(int(number), public=True),
            True,
            lan=also_lan,
        )

    def private_route(self):
        if not self.lan:
            raise ValueError("No second listener. Start the bridge with --relay and --also-lan.")
        return Route.local(self.lan, self.port)

    @property
    def address(self):
        return ("https://" if self.remote else "") + f"{self.name}:{self.android_port}"

    def settings(self):
        result = dict(host=self.host, port=self.port)
        if self.remote:
            result["relay"] = self.address
            if self.lan:
                result["also_lan"] = self.lan
        if self.tailscale:
            result["tailscale"] = True
        return result

    @classmethod
    def load(cls, info):
        if not isinstance(info, dict) or not isinstance(info.get("host"), str):
            raise ValueError("Invalid listener configuration. Restart the bridge with a private address.")
        if "relay" in info:
            if info["host"] != "127.0.0.1" or not isinstance(info["relay"], str):
                raise ValueError("Relay mode requires a loopback listener.")
            return cls.relay(info["relay"], info.get("port"), also_lan=info.get("also_lan"))
        return cls.local(info["host"], info.get("port"), tailscale=info.get("tailscale") is True)


def tailscale_address():
    """Only take this machine's address from a running Tailscale client."""
    try:
        status = json.loads(
            subprocess.check_output(["tailscale", "status", "--json"], timeout=6, stderr=subprocess.DEVNULL)
        )
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        raise ValueError(
            "Install Tailscale on the PC and connect it. Run 'tailscale status' to check."
        ) from exc
    if isinstance(status, dict) and status.get("BackendState") == "Running":
        own = status.get("TailscaleIPs")
        if not own and isinstance(status.get("Self"), dict):
            own = status["Self"].get("TailscaleIPs")
        if isinstance(own, list):
            for value in own:
                if isinstance(value, str):
                    with contextlib.suppress(ValueError):
                        if IPv4Address(value) in _TAILNET:
                            return value
    raise ValueError("No active Tailscale IPv4. Connect the PC and phone to the same tailnet.")


def ssh_command(target, forward, port):
    if not re.fullmatch(r"(?:[a-zA-Z0-9_][a-zA-Z0-9_.-]*@)?[a-zA-Z0-9][a-zA-Z0-9_.-]*", target):
        raise ValueError("Use an SSH host alias or user@host. Configure the key and port in ~/.ssh/config.")
    return [
        "ssh",
        "-N",
        "-T",
        "-o",
        "BatchMode=yes",
        "-o",
        "StrictHostKeyChecking=yes",
        "-o",
        "ForwardAgent=no",
        "-o",
        "ExitOnForwardFailure=yes",
        "-o",
        "ConnectTimeout=10",
        "-o",
        "ServerAliveInterval=20",
        "-o",
        "ServerAliveCountMax=3",
        "-o",
        "ControlMaster=no",
        "-o",
        "ControlPath=none",
        "-o",
        "ForkAfterAuthentication=no",
        "-R",
        f"127.0.0.1:{port_number(forward)}:127.0.0.1:{port_number(port)}",
        target,
    ]


async def tunnel(command, stop):
    """Own only our foreground SSH child. Do not edit the remote system or its firewall."""
    delay = 2
    while not stop.is_set():
        started = asyncio.get_running_loop().time()
        process = await asyncio.create_subprocess_exec(*command, stdin=subprocess.DEVNULL)
        try:
            status = await process.wait()
        finally:
            if process.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    process.terminate()
                try:
                    await asyncio.wait_for(process.wait(), 4)
                except TimeoutError:
                    with contextlib.suppress(ProcessLookupError):
                        process.kill()
                    await process.wait()
        if stop.is_set():
            return
        if asyncio.get_running_loop().time() - started > 90:
            delay = 2
        print(
            f"SSH tunnel stopped ({status}). Retrying in {delay}s. Check the SSH host key, login and forwarding.",
            flush=True,
        )
        with contextlib.suppress(TimeoutError):
            await asyncio.wait_for(stop.wait(), delay)
        delay = min(delay * 2, 60)


async def probe(route, cert):
    """Test the advertised TLS path without sending an HTTP credential."""
    context = ssl.create_default_context(cadata=cert.public_bytes(serialization.Encoding.PEM).decode())
    async with asyncio.timeout(10):
        _, writer = await asyncio.open_connection(
            route.name, route.android_port, ssl=context, server_hostname=route.name
        )
        try:
            leaf = writer.get_extra_info("ssl_object").getpeercert(binary_form=True)
            if leaf != cert.public_bytes(serialization.Encoding.DER):
                raise ValueError("The endpoint did not present this PC's certificate.")
        finally:
            writer.close()
            with contextlib.suppress(OSError):
                await writer.wait_closed()
