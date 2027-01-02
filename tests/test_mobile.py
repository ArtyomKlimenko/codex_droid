"""JVM tests for the client state machines. No emulator or production profile needed."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


@unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires a JDK")
class MobileState(unittest.TestCase):
    def test_mobile_state(self):
        root = Path(__file__).resolve().parents[1]
        source = root / "android/src/io/github/codexdroid"
        files = [
            source / name
            for name in (
                "Endpoint.java",
                "DraftStore.java",
                "NewChats.java",
                "RecentGroups.java",
                "ExportFile.java",
                "UpdateState.java",
                "HistoryState.java",
                "InputLimits.java",
                "WatchPolicy.java",
                "UsageSummary.java",
            )
        ]
        files.append(source / "TransferPolicy.java")
        files.append(root / "tests/MobileStateTest.java")
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run(
                ["javac", "-encoding", "UTF-8", "--release", "8", "-d", classes, *files], check=True
            )
            subprocess.run(
                ["java", "-ea", "-cp", classes, "io.github.codexdroid.MobileStateTest"], check=True
            )
