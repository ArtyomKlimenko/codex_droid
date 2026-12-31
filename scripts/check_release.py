#!/usr/bin/env python3
"""Check repository hygiene and inspect the actual release archives before uploading."""

import argparse
import ast
import json
import os
import re
import shutil
import subprocess
from pathlib import Path
from typing import TYPE_CHECKING
from zipfile import ZipFile

if TYPE_CHECKING or __package__:
    from .update_manifest import describe
else:
    from update_manifest import describe

ROOT = Path(__file__).resolve().parents[1]
# This is a guardrail, not a substitute for review or secret scanning.
PRIVATE_SUFFIXES = {
    ".pem",
    ".key",
    ".crt",
    ".cer",
    ".der",
    ".p12",
    ".jks",
    ".keystore",
    ".db",
    ".sqlite",
    ".apk",
    ".whl",
    ".env",
    ".log",
    ".idsig",
    ".zip",
    ".pyc",
}
MARKERS = {
    "private key": rb"-----BEGIN (?:EC |RSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----",
    "local user directory": rb"(?:/home/|/Users/)[A-Za-z0-9._-]+/",
    "personal access token": rb"(?:gh[pousr]_[a-zA-Z0-9]{32,}|github_pat_[A-Za-z0-9_]{40,}|sk-[A-Za-z0-9_-]{32,})",
    "bot credential": rb"\b[0-9]{7,16}:[A-Za-z0-9_-]{32,}",
    "embedded URL with credentials": rb"https?://[^/\s:]+:[^/\s]+@",
}


def require(ok, label):
    if not ok:
        raise SystemExit("Release check failed · " + label)


def scan(data, name):
    text = data.replace(b"\x00", b"")
    for kind, rule in MARKERS.items():
        require(re.search(rule, text) is None, f"{name} · {kind}")


def check_source():
    tracked = subprocess.check_output(["git", "ls-files", "-z"], cwd=ROOT).decode().split("\0")
    require("README.md" in tracked and "LICENSE" in tracked, "track documentation and license")
    for name in filter(None, tracked):
        file = ROOT / name
        require(not file.is_symlink() and file.is_file(), name)
        require(not file.name.startswith(".env") and file.suffix.lower() not in PRIVATE_SUFFIXES, name)
        if file.suffix != ".png":
            scan(file.read_bytes(), name)
    print("Source file hygiene checks passed")


def _sdk_program(name):
    sdk = Path(
        os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home() / "Android/Sdk"
    )
    folder = Path(os.environ.get("DROID_BUILD_TOOLS") or sdk / "build-tools/35.0.0")
    program = folder / name
    result = str(program) if program.is_file() else shutil.which(name)
    require(result, f"set DROID_BUILD_TOOLS to the SDK build-tools folder containing {name}")
    return result


def apk_identity(apk):
    certs = subprocess.check_output([_sdk_program("apksigner"), "verify", "--print-certs", apk], text=True)
    hashes = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", certs, re.M)
    require(len(hashes) == 1, "expected exactly one verified APK signer")
    info = subprocess.check_output([_sdk_program("aapt2"), "dump", "badging", apk], text=True)
    match = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", info, re.M)
    if match is None:
        raise SystemExit("Release check failed · APK package or version missing")
    return match[1], int(match[2]), match[3], hashes[0].lower()


def verify_upgrade(current, previous):
    old = apk_identity(previous)
    require(current[0] == old[0] == "io.github.codexdroid", "unexpected application ID")
    require(current[3] == old[3], "signing certificate differs from previous APK")
    require(current[1] > old[1], "versionCode must increase")


def check_archives(apk, wheel, channel, previous=None):
    if channel == "release":
        manifest = Path(apk).with_name("update.json")
        require(manifest.is_file(), "missing update.json beside the signed APK")
        require(json.loads(manifest.read_text()) == describe(Path(apk)), "update.json differs from APK")
    package = ast.parse((ROOT / "codex_droid/__init__.py").read_text())
    version = {
        n.targets[0].id: ast.literal_eval(n.value)
        for n in package.body
        if isinstance(n, ast.Assign) and isinstance(n.targets[0], ast.Name)
    }
    current = apk_identity(apk)
    require(
        current[:3] == ("io.github.codexdroid", version["VERSION_CODE"], version["__version__"]),
        "Android package or version differs from source",
    )
    if previous:
        verify_upgrade(current, previous)
    with ZipFile(apk) as z:
        names = z.namelist()
        require(z.testzip() is None and len(set(names)) == len(names), "APK integrity")
        require({"AndroidManifest.xml", "classes.dex", "resources.arsc"} <= set(names), "APK structure")
        allowed = "res/raw/droid_release.json"
        for name in names:
            require(not name.startswith(("lib/", "assets/", "res/raw/")) or name == allowed, name)
            require(Path(name).suffix.lower() not in PRIVATE_SUFFIXES, name)
            scan(z.read(name), name)
        meta = json.loads(z.read(allowed))
        require(
            meta == dict(code=version["VERSION_CODE"], version=version["__version__"], channel=channel),
            "APK metadata does not match package version",
        )
    with ZipFile(wheel) as z:
        names = z.namelist()
        require(z.testzip() is None and len(set(names)) == len(names), "wheel integrity")
        prefix = "codex_droid-" + version["__version__"] + ".dist-info/"
        expected = {str(p.relative_to(ROOT)) for p in (ROOT / "codex_droid").glob("*.py")}
        require({n for n in names if not n.startswith(prefix)} == expected, "unexpected payload in wheel")
        for name in names:
            content = z.read(name)
            if name in expected:
                require(content == (ROOT / name).read_bytes(), f"{name} differs from source")
            scan(content, name)
        require(prefix + "licenses/LICENSE" in names, "wheel license")
    print("APK and wheel checked against source ·", version["__version__"], channel)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("wheel", type=Path)
    parser.add_argument("--channel", choices=["release", "debug"], default="release")
    parser.add_argument(
        "--previous-apk",
        type=Path,
        help="Compare package, version and signer with the previous public APK.",
    )
    args = parser.parse_args()
    if args.channel == "release" and not args.previous_apk:
        parser.error("Pass --previous-apk with the previous public APK for the release upgrade check.")
    check_source()
    check_archives(args.apk, args.wheel, args.channel, args.previous_apk)
