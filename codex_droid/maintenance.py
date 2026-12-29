"""Disk accounting and offline, opt-in maintenance of bridge-owned files."""

import json
import re
import sqlite3
import stat
import time
from contextlib import closing

from .chat_files import FILE_ID
from .jobs import ACTIVE
from .storage import redact

_SECTIONS = ("files", "images", "incoming", "transfers")
_PART = re.compile(r"[0-9a-f]{32}\.part")
_CHAT = re.compile(r"[0-9a-f]{64}")


def _entries(path):
    try:
        if stat.S_ISDIR(path.lstat().st_mode):
            for item in path.iterdir():
                try:
                    yield item, item.lstat()
                except FileNotFoundError:
                    continue
    except FileNotFoundError:
        pass


def inventory(root):
    """Logical bytes, excluding links. A live profile can change during the scan."""
    counts = dict.fromkeys((*_SECTIONS, "databases", "other"), 0)
    for child, info in _entries(root):
        if stat.S_ISREG(info.st_mode):
            db = child.name.partition("-")[0] in ("tasks.sqlite", "device.sqlite")
            counts["databases" if db else "other"] += info.st_size
        elif stat.S_ISDIR(info.st_mode):
            group = child.name if child.name in _SECTIONS else "other"
            todo = [child]
            while todo:
                for path, st in _entries(todo.pop()):
                    if stat.S_ISREG(st.st_mode):
                        counts[group] += st.st_size
                    elif stat.S_ISDIR(st.st_mode):
                        todo.append(path)
    return counts


def _discard(path, info):
    try:
        current = path.lstat()
        if info != current or not stat.S_ISREG(current.st_mode) or current.st_nlink != 1:
            return 0
        path.unlink()
        return current.st_size
    except FileNotFoundError:
        return 0


def cleanup(root):
    """Requires the bridge lock. Leave the archives and task records intact."""
    cutoff = int(time.time()) - 86400
    removed = 0
    database = root / "tasks.sqlite"
    if database.exists() and stat.S_ISREG(database.lstat().st_mode):
        with closing(sqlite3.connect(database)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            protected = set()
            for (record,) in db.execute("SELECT data FROM job"):
                job = json.loads(record)
                if job["state"] in ACTIVE:
                    protected.update(job.get("recoverUploads", ()))
            for path, info in _entries(root / "incoming"):
                if not FILE_ID.fullmatch(path.name) or path.name in protected or info.st_mtime >= cutoff:
                    continue
                row = db.execute("SELECT ts FROM upload WHERE id=?", (path.name,)).fetchone()
                if row and row[0] < cutoff and stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
                    removed += _discard(path, info)
                    if not path.exists():
                        db.execute("DELETE FROM upload WHERE id=?", (path.name,))
    for path, info in _entries(root / "transfers"):
        if _PART.fullmatch(path.name) and info.st_mtime < cutoff:
            removed += _discard(path, info)
    return removed


def documents(root):
    """Only unambiguous single-file entries. Never traverse the local image archive."""
    for chat, info in _entries(root / "files"):
        if not _CHAT.fullmatch(chat.name) or not stat.S_ISDIR(info.st_mode):
            continue
        for document, directory in _entries(chat):
            if not FILE_ID.fullmatch(document.name) or not stat.S_ISDIR(directory.st_mode):
                continue
            entries = list(_entries(document))
            if len(entries) == 1:
                path, st = entries[0]
                if stat.S_ISREG(st.st_mode) and st.st_nlink == 1:
                    yield document.name, path, st


def _label(path, info):
    name = json.dumps(redact(path.name), ensure_ascii=False)
    return f"{name} ({info.st_size:,} bytes)"


def remove_document(root, file_id, confirm):
    matches = [(p, st) for uid, p, st in documents(root) if uid == file_id]
    if len(matches) != 1:
        raise ValueError("No unique archived document with this ID.")
    path, info = matches[0]
    print(f"Delete {_label(path, info)} permanently? Its chat link will stop working.")
    answer = f"DELETE {file_id}"
    if confirm(f"Type {answer} to confirm: ") != answer:
        raise ValueError("Cancelled. Document preserved.")
    if (file_id, path, info) not in documents(root):
        raise ValueError("The archive changed. Check the listing and retry.")
    size = _discard(path, info)
    path.parent.rmdir()
    return size


def report(root, listing=False):
    for group, size in inventory(root).items():
        print(f"{group:12} {size:15,} bytes")
    print("Uploads expire after 24 hours. Old tasks are pruned after 30 days except the latest 100.")
    print("Documents and images have no automatic expiry. Images can be referenced by desktop chats.")
    print("--clean removes only expired uploads and stale partial transfers. Stop the bridge first.")
    if listing:
        for uid, path, info in documents(root):
            print(uid, _label(path, info))
    else:
        print("Use --documents for archived document names and IDs, --delete-document ID to remove one.")
