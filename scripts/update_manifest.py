#!/usr/bin/env python3
"""Describe the final signed APK served by GitHub Releases."""

import hashlib
import json
import re
import sys
from pathlib import Path
from zipfile import ZipFile


def describe(apk: Path) -> dict:
    with ZipFile(apk) as archive:
        meta = json.loads(archive.read("res/raw/droid_release.json"))
    if (
        meta["channel"] != "release"
        or type(meta["code"]) is not int
        or not 1 <= meta["code"] <= 2_100_000_000
        or not re.fullmatch(r"[0-9]{1,6}(\.[0-9]{1,6}){2}", meta["version"])
        or not 0 < apk.stat().st_size <= 52 * 1024 * 1024
    ):
        raise ValueError("Expected a stable Codex Droid release APK")
    return dict(
        version=meta["version"],
        code=meta["code"],
        size=apk.stat().st_size,
        sha256=hashlib.sha256(apk.read_bytes()).hexdigest(),
    )


if __name__ == "__main__":
    apk, destination = map(Path, sys.argv[1:])
    destination.write_text(json.dumps(describe(apk)) + "\n", encoding="utf-8")
