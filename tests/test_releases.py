import hashlib
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

from scripts.update_manifest import describe


class Releases(unittest.TestCase):
    def test_manifest_matches_packaged_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "Codex-Droid.apk"
            for channel in ("release", "debug"):
                with ZipFile(apk, "w") as archive:
                    archive.writestr(
                        "res/raw/droid_release.json",
                        json.dumps(dict(code=12, version="2.3.4", channel=channel)),
                    )
                if channel == "debug":
                    with self.assertRaises(ValueError):
                        describe(apk)
                    continue
                self.assertEqual(
                    describe(apk),
                    dict(
                        code=12,
                        version="2.3.4",
                        size=apk.stat().st_size,
                        sha256=hashlib.sha256(apk.read_bytes()).hexdigest(),
                    ),
                )

    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires a JDK")
    def test_android_release_source(self):
        root = Path(__file__).resolve().parents[1]
        source = root / "android/src/io/github/codexdroid/ReleaseSource.java"
        test = root / "tests/ReleaseSourceTest.java"
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run(
                ["javac", "-encoding", "UTF-8", "-d", classes, source, test], check=True
            )
            subprocess.run(
                ["java", "-ea", "-cp", classes, "io.github.codexdroid.ReleaseSourceTest"], check=True
            )
