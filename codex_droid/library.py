"""A small, authenticated projection of the account's visible Codex workspaces."""

import asyncio
import contextlib
import hashlib
import json
import re
import secrets
import time
from collections import OrderedDict
from pathlib import Path

from .chat_files import ChatFiles, display_attachments
from .codex_adapter import CodexAdapter, _activity, _connection, _writer_held
from .lang import tr
from .projects import codex_folders
from .storage import private_write, redact


class Problem(Exception):
    def __init__(self, message, status=400):
        super().__init__(message)
        self.status = status


def load(path):
    if not path.is_file():
        return {}
    return json.loads(path.read_text())


def clean(value, size=240):
    return " ".join(redact(value or "").split())[:size]


def project_key(folder):
    source = folder.project_id or folder.cwd
    if not source:
        return "loose"
    return hashlib.sha256(source.encode()).hexdigest()[:20]


def short_message(message):
    for prefix, role in (("Вы · ", "me"), ("Codex · ", "bot")):
        if message.startswith(prefix):
            message = message[len(prefix) :]
            break
    else:
        role = "bot"
    message = display_attachments(redact(message))
    message = re.sub(r"\n*<droid_files>.*?</droid_files>\s*$", "", message, flags=re.S)
    return {"role": role, "text": message.strip()}


class Library:
    def __init__(self, root, adapter=None, *, workspace=None):
        self.root = root
        self.workspace = Path(workspace or Path.cwd()).resolve()
        self.adapter = adapter or CodexAdapter(self.workspace)
        self.chats = {}
        self.folders = {}

        self.refreshed = -100
        self.lock = asyncio.Lock()
        self.cursors = OrderedDict()
        self.history_cache = OrderedDict()
        self.discovered = {}
        self.assignments = load(root / "assignments.json")
        self.prefs = load(root / "prefs.json")

    def personal(self, key, value):
        self.prefs[key] = value
        private_write(self.root / "prefs.json", json.dumps(self.prefs))

    def remember(self, tid, title, folder, model, effort):
        if folder in self.folders:
            target = self.folders[folder]
            if target.project_id:
                self.assignments[tid] = target.project_id
                private_write(self.root / "assignments.json", json.dumps(self.assignments))
            cwd = target.cwd
        else:
            cwd = self.workspace
        self.discovered[tid] = dict(
            id=tid,
            title=clean(title, 100),
            updated=time.time(),
            model=model,
            effort=effort,
            cwd=str(cwd or self.workspace),
            project_id=self.assignments.get(tid),
        )
        self.invalidate(tid)

    def invalidate(self, tid):
        self.history_cache.pop(tid, None)
        self.refreshed = -100

    async def refresh(self, force=False):
        async with self.lock:
            if time.monotonic() - self.refreshed < (0.5 if force else 18):
                return
            rows = await self.adapter.list_chats(details=True)
            index = {x["id"]: x.copy() for x in rows}
            for tid, row in list(self.discovered.items()):
                if tid in index or time.time() - row["updated"] > 180:
                    del self.discovered[tid]
                else:
                    index[tid] = row.copy()
            folders = {}
            for f in codex_folders(list(index.values()), self.assignments):
                fid = project_key(f)
                folders[fid] = f
                for c in f.chats:
                    c["folder"] = fid
            self.chats, self.folders = index, folders
            self.refreshed = time.monotonic()

    async def home(self, force=False):
        await self.refresh(force)
        folders = [
            dict(id=key, title=clean(f.label, 80), count=len(f.chats), create=bool(f.cwd))
            for key, f in self.folders.items()
        ]
        chats = []
        for tid, c in self.chats.items():
            prefs = self.prefs.get(tid, {})
            chats.append(
                dict(
                    id=tid,
                    title=clean(c["title"], 180),
                    folder=c.get("folder", ""),
                    updated=int(c.get("updated") or 0),
                    model=prefs.get("model") or c.get("model") or "",
                    effort=prefs.get("effort") or c.get("effort") or "",
                    active=c.get("active", False),
                    started=c.get("started", 0),
                )
            )
        chats.sort(key=lambda c: -c["updated"])
        return dict(chats=chats, folders=folders)

    async def chat(self, tid):
        if not tid:
            raise Problem(tr("Выберите чат.", "Select a chat."))
        await self.refresh()
        if tid not in self.chats:
            await self.refresh(True)
        if tid not in self.chats:
            raise Problem(
                tr("Чат не найден. Обновите список проектов.", "Chat not found. Refresh projects."), 404
            )
        return self.chats[tid]

    async def destination(self, fid):
        if not fid:
            return dict(cwd=str(self.workspace))
        await self.refresh()
        folder = self.folders.get(fid)
        if not folder or not folder.cwd or not Path(folder.cwd).is_dir():
            raise Problem(
                tr("Эта папка недоступна для нового чата.", "This folder is unavailable for new chats.")
            )
        return dict(cwd=folder.cwd, project_id=folder.project_id)

    def files(self, tid):
        return ChatFiles(self.root / "files", tid)

    def images(self, tid):
        return ChatFiles(self.root / "images", tid)

    async def persist_images(self, tid, paths):
        """Codex Desktop reopens localImage paths after the request directory is gone."""
        archive = self.images(tid)
        saved = []
        for path in paths:
            with path.open("rb") as stream:
                doc = await asyncio.to_thread(archive.save, re.sub(r"^\d{2}_", "", path.name), stream)
            saved.append(archive.directory / doc.id / doc.name)
        return saved

    def image_refs(self, tid, paths):
        # A localImage can also be a screenshot from Desktop or an unrelated
        # path. Never expose a filesystem path or open it directly from history.
        archive = self.images(tid)
        refs = []
        for raw in paths[:20]:
            path = Path(raw)
            if path.parent.parent != archive.directory:
                continue
            key = path.parent.name
            with contextlib.suppress(ValueError, OSError):
                with archive.open(key) as (name, stream):
                    if name == path.name:
                        refs.append(dict(id=key, name=name, size=stream.seek(0, 2)))
        return refs

    def documents(self, tid):
        archive = self.files(tid)
        items = []
        for doc in archive.list():
            path = archive.directory / doc.id
            items.append(
                dict(
                    id=doc.id,
                    name=doc.name,
                    size=(path / doc.name).stat().st_size,
                    updated=int(path.stat().st_mtime),
                )
            )
        return items

    async def settings(self, tid, fid=""):
        if tid:
            chat = await self.chat(tid)
            opts = await self.adapter.model_options(tid, cwd=chat["cwd"])
        else:
            target = await self.destination(fid)
            opts = await self.adapter.model_options(cwd=target["cwd"])
        mobile = {**opts, "preferences": self.prefs.get(tid, {}) if tid else {}}
        mobile["canPlan"] = bool(opts.get("models"))
        if not opts.get("models"):
            mobile["note"] = (
                tr("Codex пока не вернул список моделей.", "Codex has not returned the model list yet.")
                if opts.get("unavailable")
                else tr(
                    "Чатом управляет другое окно Codex на ПК. Новое сообщение можно добавить ",
                    "Another window controls this chat. Queue a new message with the current ",
                )
                + tr(
                    "в очередь с настройками этого чата. Сменить их можно в окне на ПК.",
                    "settings or change them in that window.",
                )
            )
        return mobile

    async def history(self, tid, token="", force=False):
        await self.chat(tid)
        if token:
            if token not in self.cursors or self.cursors[token][0] != tid:
                raise Problem(
                    tr("Страница устарела. Обновите чат.", "Page expired. Refresh the chat."), 409
                )
            _, cursor, leftover = self.cursors[token]
        else:
            cursor, leftover = None, []
            cached = self.history_cache.get(tid)
            if not force and cached and time.monotonic() - cached[0] < 5:
                return cached[1]
        if leftover:
            messages = list(leftover)
        else:
            raw, cursor = await self.adapter.history_page(tid, cursor, include_images=True)
            messages = []
            for item in raw:
                images = []
                if isinstance(item, tuple):
                    item, paths = item
                    images = self.image_refs(tid, paths)
                    for _ in images:
                        item = item.removesuffix("\n[Изображение]")
                row = short_message(item)
                if not row["text"] and not images:
                    continue
                text = row["text"] or tr("Фото", "Photo")
                # Bound the cost of a single TextView, even for long copied logs.
                offset = 0
                while offset < len(text):
                    end = min(len(text), offset + 4800)
                    if end < len(text):
                        split = max(
                            text.rfind("\n", offset + 3000, end), text.rfind(" ", offset + 3000, end)
                        )
                        if split >= 0:
                            end = split + 1
                    messages.append(dict(role=row["role"], text=text[offset:end], continuation=offset != 0))
                    if offset == 0 and images:
                        messages[-1]["images"] = images
                    offset = end
        # Always open the latest messages. Keep the rest behind opaque, chat-bound cursors.
        extra, messages = messages[:-16], messages[-16:]
        more = ""
        if extra or cursor is not None:
            more = secrets.token_hex(12)
            self.cursors[more] = (tid, cursor, extra)
            while len(self.cursors) > 80:
                self.cursors.popitem(last=False)
        result = dict(messages=messages, older=more, files=self.documents(tid) if not token else [])
        if not token:
            self.history_cache[tid] = (time.monotonic(), result)
            while len(self.history_cache) > 20:
                self.history_cache.popitem(last=False)
        return result

    async def live(self, tid):
        await self.chat(tid)
        if not _writer_held(tid) and not self.chats[tid].get("active"):
            return dict(active=False)
        async with _connection(self.workspace) as rpc:
            recent = await rpc.call(
                "thread/turns/list",
                dict(threadId=tid, limit=1, itemsView="notLoaded", sortDirection="desc"),
            )
            t = next(iter(recent["data"]), None)
            if not t or t.get("completedAt") or t.get("status") in ("failed", "completed"):
                return dict(active=False)
            items = await rpc.call(
                "thread/items/list", dict(threadId=tid, turnId=t["id"], limit=6, sortDirection="desc")
            )
            phase = next(
                (p for q in items["data"] if (p := _activity(q["item"]))),
                tr("Codex работает", "Codex is working"),
            )
            return dict(active=True, phase=clean(phase, 230), started=t.get("startedAt") or time.time())
