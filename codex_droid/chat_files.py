"""Private, per-chat archive of documents offered to the paired device."""

import contextlib
import errno
import hashlib
import os
import re
import stat
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import unquote

from .lang import tr
from .storage import redact

MAX_FILE = 50_000_000
FILE_ID = re.compile(r"[a-f0-9]{32}")
FILE_MARKER = re.compile(r"^\[\[DROID_FILE:([^\r\n]+?)\]\]$", re.M)
_MARKDOWN_LINK = re.compile(
    r"!?\[[^\[\]\r\n]*\]\(\s*(?:<([^<>\r\n]+)>|((?:[^()\r\n]|\([^()\r\n]*\))+))\s*\)"
)
_CITATION = re.compile(r':codex-file-citation\{[^{}\n]*?\bpath="([^"\n]+)"[^{}\n]*\}')


def _validate_name(name):
    if (
        not name
        or Path(name).name != name
        or name in (".", "..")
        or any(ord(c) < 32 or c in '\\"' for c in name)
    ):
        raise ValueError(tr("Некорректное имя вложения.", "Invalid attachment name."))


@contextlib.contextmanager
def _open_beneath(root, path):
    if path.is_absolute() or ".." in path.parts:
        raise ValueError(tr("Некорректный путь вложения.", "Invalid attachment path."))
    _validate_name(path.name)
    label = redact(path.name)[:100]
    try:
        with contextlib.ExitStack() as stack:
            flags = os.O_DIRECTORY | os.O_NOFOLLOW
            directory_path = Path(root).absolute() / path.parent
            directory = os.open(directory_path.anchor, flags)
            stack.callback(os.close, directory)
            for part in directory_path.parts[1:]:
                directory = os.open(part, flags, dir_fd=directory)
                stack.callback(os.close, directory)
            fd = os.open(path.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    except OSError:
        raise ValueError(tr(f"Файл «{label}» недоступен для отправки.", f"Cannot send {label}.")) from None
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_FILE:
            raise ValueError(
                tr(
                    f"Нужна обычная копия файла «{label}» до 50 МБ.",
                    f"Use a regular copy of {label}, up to 50 MB.",
                )
            )
        with os.fdopen(fd, "rb", closefd=False) as stream:
            yield stream
    finally:
        os.close(fd)


def open_attachment(outbox, name):
    """A file marker always names a direct child of this turn's outbox."""
    _validate_name(name)
    return _open_beneath(outbox, Path(name))


@dataclass(frozen=True)
class File:
    id: str
    name: str


def attachment_digest(chat_id, name):
    """Android verifies the first 32 hex characters after hashing the original bytes."""
    return hashlib.sha256((chat_id + "\0" + name + "\0").encode())


def _local_document(target):
    target = unquote(target.strip())
    if target.startswith("sandbox:/mnt/data/"):
        target = target.removeprefix("sandbox:")
    elif target.startswith("file:///"):
        target = target.removeprefix("file://")
    if ":" in target or target.startswith("//"):
        return None
    path = Path(target)
    return (
        path if path.suffix.lower() in {".docx", ".pdf", ".png", ".jpg", ".jpeg", ".webp", ".gif"} else None
    )


def display_attachments(text, names=None):
    def reference(name):
        if names is not None and name not in names and len(names) < 100:
            names.append(name)
        return tr("Файл · ", "File · ") + name

    def label(match):
        path = _local_document(match[1] or match[2])
        return reference(path.name) if path else match[0]

    text = re.sub(r"^## ([^/\n]+): /[^\n]+$", lambda match: reference(match[1]), text, flags=re.M)
    text = FILE_MARKER.sub(lambda match: reference(Path(match[1]).name), text)
    text = _CITATION.sub(lambda match: reference(Path(match[1]).name), text)
    return _MARKDOWN_LINK.sub(label, text)


def _document_links(answer, root):
    # Only local documents explicitly linked in the owner's trusted final answer.
    links = [match[1] or match[2] for match in _MARKDOWN_LINK.finditer(answer)]
    links.extend(m[1] for m in _CITATION.finditer(answer) if 'purpose="output"' in m[0])
    for link in links:
        target = _local_document(link)
        if target is None or ".." in target.parts:
            continue
        path = root / target
        for allowed in (root, Path("/mnt/data")):
            if path.is_relative_to(allowed):
                yield allowed, path.relative_to(allowed)
                break


def published_attachments(answer, outbox):
    """Accept published documents linked in the answer inside this turn's outbox."""

    def marker(match):
        path = Path(match[1])
        if path.parent in (outbox, Path("files")):
            return f"[[DROID_FILE:{path.name}]]"
        return match[0]

    answer = FILE_MARKER.sub(marker, answer)
    names = set(FILE_MARKER.findall(answer))
    for base, rel in _document_links(answer, outbox.parent):
        path = base / rel
        if path.parent != outbox or path.name in names:
            continue
        # open_attachment will check for links and size again on publication.
        with open_attachment(outbox, path.name):
            names.add(path.name)
            answer += f"\n[[DROID_FILE:{path.name}]]"
    return answer


class ChatFiles:
    """An archive for the selected chat."""

    def __init__(self, root, chat_id):
        self.chat_id = chat_id
        self.directory = Path(root) / hashlib.sha256(chat_id.encode()).hexdigest()
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)

    def save(self, name, stream):
        """Snapshot a checked attachment, preserving the stream for the sender."""
        _validate_name(name)
        digest = attachment_digest(self.chat_id, name)
        position = stream.tell()
        with tempfile.TemporaryDirectory(dir=self.directory) as tmp:
            target = Path(tmp) / name
            try:
                with target.open("xb") as dest:
                    os.fchmod(dest.fileno(), 0o600)
                    while block := stream.read(1024 * 1024):
                        if dest.tell() + len(block) > MAX_FILE:
                            raise ValueError(
                                tr("Размер вложения превышает 50 МБ.", "Attachments cannot exceed 50 MB.")
                            )
                        digest.update(block)
                        dest.write(block)
                    dest.flush()
                    os.fsync(dest.fileno())
            finally:
                stream.seek(position)
            key = digest.hexdigest()[:32]
            # Publish bytes and name together. Retrying a delivery cannot
            # overwrite older versions or expose a half-written file.
            try:
                os.rename(tmp, self.directory / key)
            except OSError as exc:
                if exc.errno not in (errno.EEXIST, errno.ENOTEMPTY):
                    raise
            now = time.time_ns()
            os.utime(self.directory / key, ns=(now, now), follow_symlinks=False)
        return File(key, name)

    def _entry(self, file_id):
        if not FILE_ID.fullmatch(file_id):
            raise ValueError(tr("Файл не найден.", "File not found."))
        directory = self.directory / file_id
        if directory.is_symlink() or not directory.is_dir():
            raise ValueError(tr("Файл не найден.", "File not found."))
        paths = list(directory.iterdir())
        if len(paths) != 1 or not stat.S_ISREG(paths[0].lstat().st_mode):
            raise ValueError(tr("Файл недоступен.", "File unavailable."))
        return File(file_id, paths[0].name)

    def scan(self):
        """Validate each entry independently, even if a file disappears during the scan."""
        entries = []
        unavailable = 0
        try:
            for path in self.directory.iterdir():
                if not FILE_ID.fullmatch(path.name):
                    continue
                try:
                    doc = self._entry(path.name)
                    _validate_name(doc.name)
                    info = (path / doc.name).lstat()
                    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > MAX_FILE:
                        raise ValueError()
                    entries.append((doc, info.st_size, path.lstat().st_mtime_ns))
                except (ValueError, OSError):
                    unavailable += 1
        except OSError:
            unavailable += 1
        entries.sort(key=lambda item: item[2], reverse=True)
        return entries, unavailable

    def list(self):
        return [doc for doc, _, _ in self.scan()[0]]

    @contextlib.contextmanager
    def open(self, file_id):
        doc = self._entry(file_id)
        with _open_beneath(self.directory, Path(doc.id) / doc.name) as stream:
            yield doc.name, stream
