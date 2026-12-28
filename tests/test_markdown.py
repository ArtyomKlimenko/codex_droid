import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class MobileReplies(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires a JDK")
    def test_markdown_blocks(self):
        root = Path(__file__).resolve().parents[1]
        parser = root / "android/src/io/github/codexdroid/Markdown.java"
        test = root / "tests/MarkdownTest.java"
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run(
                ["javac", "-encoding", "UTF-8", "-d", classes, parser, test], check=True
            )
            subprocess.run(
                ["java", "-ea", "-cp", classes, "io.github.codexdroid.MarkdownTest"], check=True
            )
