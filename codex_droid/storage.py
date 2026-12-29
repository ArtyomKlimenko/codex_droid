"""Storage specific to one Unix account. Nothing is written into the checkout."""

import os
import re
import tempfile
from pathlib import Path

STATE = Path(os.environ.get("CODEX_DROID_HOME", "~/.local/state/codex-droid")).expanduser().resolve()


def private_write(path, data):
    tmp = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as out:
            tmp = Path(out.name)
            out.write(data)
            out.flush()
            os.fsync(out.fileno())
        tmp.replace(path)
    finally:
        if tmp is not None:
            tmp.unlink(missing_ok=True)


def redact(value):
    """Best-effort filtering of common API tokens in text. This is a trusted client."""
    return re.sub(
        r"(?<!\w)(?:sk-[\w-]{25,}|\d{5,16}:[\w-]{30,}|gh[pousr]_[\w-]{30,})", "[redacted]", str(value)
    )


def filename(raw):
    base = raw.replace("\\", "/").split("/")[-1]
    safe = "".join(c if c.isalnum() or c in "-_. " else "_" for c in base)
    name = Path(safe.strip(" .") or "file")
    return name.stem.encode()[:150].decode(errors="ignore") + name.suffix[:16]


def is_image_file(path):
    with path.open("rb") as source:
        return image_header(source.read(12))


def image_header(header):
    return (
        header.startswith((b"\x89PNG\r\n\x1a\n", b"\xff\xd8\xff", b"GIF87a", b"GIF89a"))
        or header[:4] == b"RIFF"
        and header[8:] == b"WEBP"
    )
