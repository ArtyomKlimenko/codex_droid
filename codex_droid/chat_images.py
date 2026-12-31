"""Read-only, per-chat references to local images in completed Codex replies."""

import contextlib
import hashlib
import os
import re
import threading
from collections import OrderedDict
from pathlib import Path
from urllib.parse import unquote

from .chat_files import _CITATION, _MARKDOWN_LINK, _open_beneath, attachment_digest
from .lang import tr
from .storage import image_header, redact

# Recognize links, output citations and explicit local paths. Never fetch a remote URL.
_QUOTED_PATH = re.compile(r"`([^`\r\n]{1,2048})`")
_IMAGE_PATH = re.compile(r"^(?:[-*] )?([^\r\n]{1,2048})$", re.M)
_INLINE_PATH = re.compile(
    r"(?<!\S)((?:file://)?/(?!/)[^\s<>`]{1,2048}?\.(?:png|jpe?g|gif|webp))(?=[.,!?;)]?(?:\s|$))", re.I
)
_SUFFIXES = (".png", ".jpeg", ".jpg", ".gif", ".webp")


def _version(stream):
    st = os.fstat(stream.fileno())
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns


class ChatImages:
    """Issue opaque IDs without copying a project's images into permanent phone storage."""

    def __init__(self):
        self._refs = OrderedDict()
        self._lock = threading.Lock()

    def register(self, tid, cwd, target):
        if not isinstance(target, str) or not target or len(target) > 4096:
            return None
        target = unquote(target.removeprefix("file://")) if target.startswith("file:///") else target
        if ":" in target or target.startswith("//") or "\0" in target:
            return None
        path = Path(target)
        if path.suffix.lower() not in _SUFFIXES or ".." in path.parts:
            return None
        home = Path(os.environ.get("CODEX_HOME", Path.home() / ".codex"))
        root = home / "generated_images" / tid
        if not re.fullmatch(r"[a-zA-Z0-9_-]+", tid) or not path.is_relative_to(root):
            root = Path(cwd or "")
            # Some chats have no project. Never treat a home directory or the
            # whole computer as a workspace from which to publish images.
            if (
                not root.is_absolute()
                or ".." in root.parts
                or root in (Path.home(), home)
                or len(root.parts) < 3
            ):
                return None
        rel = (root / path).relative_to(root)
        if not rel.parts or any(part.startswith(".") for part in rel.parts):
            return None
        name = redact(rel.name)
        with _open_beneath(root, rel) as stream:
            version = _version(stream)
            if not image_header(stream.read(12)):
                return None
            source = root, rel, version
            with self._lock:
                # Avoid rehashing a large original on every visit to the same page.
                for (owner, key), ref in reversed(self._refs.items()):
                    if owner == tid and ref == source:
                        self._refs.move_to_end((tid, key))
                        return dict(id=key, name=name, size=version[2])
            stream.seek(0)
            digest = hashlib.file_digest(stream, lambda: attachment_digest(tid, name))
            if _version(stream) != version:
                return None
            key = digest.hexdigest()[:32]
        with self._lock:
            self._refs[tid, key] = source
            self._refs.move_to_end((tid, key))
            while len(self._refs) > 1024:
                self._refs.popitem(last=False)
        return dict(id=key, name=name, size=version[2])

    def reply(self, tid, cwd, text, generated=()):
        """Only explicit links in assistant replies and structured generated outputs."""
        if not generated and not re.search(r"\.(?:png|jpe?g|gif|webp)\b", text, re.I):
            return text, []
        images: list[dict] = []
        seen: set[str] = set()
        attempts = 0

        def add(target):
            nonlocal attempts
            if len(images) >= 12 or attempts >= 32:
                return False
            if not isinstance(target, str) or not target.lower().endswith(_SUFFIXES):
                return False
            attempts += 1
            with contextlib.suppress(ValueError, OSError):
                ref = self.register(tid, cwd, target)
                if ref:
                    if ref["id"] not in seen:
                        images.append(ref)
                        seen.add(ref["id"])
                    return True
            return False

        def link(match):
            target = unquote(match[1] or match[2])
            if not add(target):
                return match[0]
            label = match[0].split("]", 1)[0].lstrip("![")
            return label if label and label != target else ""

        def local(match):
            target = match[1].strip()
            if not add(target):
                return match[0]
            if match.re is _INLINE_PATH:
                return redact(Path(target).name)
            return ""

        for path in generated[:12]:
            add(path)
        text = _CITATION.sub(
            lambda m: "" if 'purpose="output"' in m[0] and add(unquote(m[1])) else m[0], text
        )
        text = _MARKDOWN_LINK.sub(link, text)
        text = _QUOTED_PATH.sub(local, text)
        text = _IMAGE_PATH.sub(local, text)
        return _INLINE_PATH.sub(local, text).strip(), images

    @contextlib.contextmanager
    def open(self, tid, key, archive):
        with self._lock:
            ref = self._refs.get((tid, key))
        if not ref or (archive.directory / key).is_dir():
            with archive.open(key) as attachment:
                yield attachment
            return
        root, rel, version = ref
        with _open_beneath(root, rel) as stream:
            if _version(stream) != version:
                raise ValueError(
                    tr("Изображение изменилось. Обновите чат.", "Image changed. Refresh chat.")
                )
            yield redact(rel.name), stream
