"""A small, authenticated projection of the account's visible Codex workspaces."""

import asyncio
import contextlib
import hashlib
import json
import re
import secrets
import time
from collections import OrderedDict
from dataclasses import dataclass
from pathlib import Path

from .chat_files import ChatFiles, display_attachments
from .chat_images import ChatImages
from .codex_adapter import CodexAdapter, _activity, _connection, _writer_held
from .lang import language, tr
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


def short_message(message, names=None):
    for prefix, role in (("Вы · ", "me"), ("Codex · ", "bot")):
        if message.startswith(prefix):
            message = message[len(prefix) :]
            break
    else:
        role = "bot"
    message = re.sub(r"\n*<droid_files>.*?</droid_files>\s*$", "", message, flags=re.S)
    message = display_attachments(redact(message), names if role == "bot" else None)
    return {"role": role, "text": message.strip()}


@dataclass(frozen=True, slots=True)
class _HistoryCursor:
    """Replays share one formatted CLI page and its original file references."""

    key: tuple[str, str]
    remote: str | None
    rows: list[dict]
    end: int
    refs: dict[str, str]


class Library:
    def __init__(self, root, adapter=None, *, workspace=None):
        self.root = root
        self.workspace = Path(workspace or Path.cwd()).resolve()
        self.adapter = adapter or CodexAdapter(self.workspace)
        self.chats = {}
        self.folders = {}

        self.refreshed = -100.0
        self.indexed = -100.0
        self.lock = asyncio.Lock()
        self.cursors: OrderedDict[str, _HistoryCursor] = OrderedDict()
        self.pages = OrderedDict()
        self.catalog = None
        self.changes = 0
        self.history_cache = OrderedDict()
        self.chat_images = ChatImages()
        self.history_order = 0
        self.discovered = {}
        self.assignments = load(root / "assignments.json")
        self.prefs = load(root / "prefs.json")

    def personal(self, key, value):
        updated = {**self.prefs, key: value}
        private_write(self.root / "prefs.json", json.dumps(updated))
        self.prefs = updated
        self.changes += 1
        self.catalog = None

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
        self.changes += 1
        for key in list(self.history_cache):
            if key[0] == tid:
                self.history_cache.pop(key)
        self.refreshed = -100

    async def refresh(self, force=False):
        async with self.lock:
            if time.monotonic() - self.refreshed < (0.5 if force else 18):
                return
            changes = self.changes
            rows, projects = await self.adapter.list_library()
            index = {x["id"]: x.copy() for x in rows}
            for tid, row in list(self.discovered.items()):
                if tid in index or time.time() - row["updated"] > 180:
                    del self.discovered[tid]
                else:
                    index[tid] = row.copy()
            self.chats, self.folders = (
                index,
                await asyncio.to_thread(self._group, index, self.assignments.copy(), projects),
            )
            self.indexed = time.monotonic()
            self.refreshed = self.indexed if changes == self.changes else -100
            self.catalog = None

    @staticmethod
    def _group(index, assignments, projects):
        folders = {}
        for folder in codex_folders(list(index.values()), assignments, projects):
            fid = project_key(folder)
            folders[fid] = folder
            for chat in folder.chats:
                chat["folder"] = fid
        return folders

    @staticmethod
    def _catalog(chats, folders, preferences):
        projects = [
            dict(id=key, title=clean(f.label, 80), count=len(f.chats), create=bool(f.cwd))
            for key, f in folders.items()
        ]
        rows = []
        for tid, c in chats.items():
            prefs = preferences.get(tid, {})
            rows.append(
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
        rows.sort(key=lambda c: -c["updated"])
        return rows, projects

    @staticmethod
    def _select(rows, query, folder, favorites, activity):
        needle = query.strip().casefold()
        selected = [
            row
            for row in rows
            if (not folder or row["folder"] == folder)
            and (favorites is None or row["id"] in favorites)
            and (not needle or needle in row["title"].casefold())
        ]
        selected.sort(
            key=lambda c: -max(c["updated"], c["started"] if c["active"] else 0, activity.get(c["id"], 0))
        )
        return selected, [row for row in rows if row["active"]]

    def _page(self, rows, start, size, expires):
        end = start + size
        cursor = ""
        if end < len(rows):
            cursor = secrets.token_hex(16)
            self.pages[cursor] = (rows, end, size, expires)
            while len(self.pages) > 32:
                self.pages.popitem(last=False)
        return dict(paging=1, chats=rows[start:end], total=len(rows), next=cursor)

    async def home(self, force=False, *, options=None, activity=None):
        opts = options or {}
        paged = "pageSize" in opts
        size = opts.get("pageSize")
        if paged:
            if type(size) is not int or not 1 <= size <= 200:
                raise Problem(tr("Неверный размер страницы.", "Invalid page size."))
            now = time.monotonic()
            for cursor, entry in tuple(self.pages.items()):
                if entry[3] <= now:
                    del self.pages[cursor]
            if cursor := opts.get("cursor"):
                # Each cursor pins the ordered result, so sorting a fresh list never
                # changes which IDs a subsequent page from this snapshot contains.
                entry = self.pages.get(cursor)
                if not entry or entry[2] != size:
                    raise Problem(tr("Обновите список чатов.", "Refresh the chat list."), 409)
                return self._page(*entry)
        await self.refresh(force)
        catalog = self.catalog
        if catalog is None:
            current = self.chats
            revision = self.changes
            catalog = await asyncio.to_thread(self._catalog, current, self.folders, self.prefs.copy())
            if current is self.chats and revision == self.changes:
                self.catalog = catalog
        rows, folders = catalog
        if not paged:
            return dict(chats=rows, folders=folders)
        query, folder = opts.get("query", ""), opts.get("folder", "")
        favorites = opts.get("favorites")
        if (
            not isinstance(query, str)
            or len(query) > 1000
            or favorites is not None
            and (
                not isinstance(favorites, list)
                or len(favorites) > 20000
                or any(not isinstance(key, str) or len(key) > 220 for key in favorites)
            )
        ):
            raise Problem(tr("Проверьте параметры поиска.", "Invalid search parameters."))
        selected, active = await asyncio.to_thread(
            self._select, rows, query, folder, None if favorites is None else set(favorites), activity or {}
        )
        return dict(
            **self._page(selected, 0, size, time.monotonic() + 300), folders=folders, activeChats=active
        )

    async def chat(self, tid):
        if not tid:
            raise Problem(tr("Выберите чат.", "Select a chat."))
        # A changed turn invalidates the home feed and its history, not the identity
        # of every chat. Keep the same 18 s validation window for known chat IDs.
        if tid in self.chats and time.monotonic() - self.indexed < 18:
            return self.chats[tid]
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
        # Desktop uploads outside the project are not implicitly available.
        # Only accept a checked image reference or this chat's private copy.
        archive = self.images(tid)
        refs = []
        for raw in paths[:20]:
            path = Path(raw)
            if path.parent.parent != archive.directory:
                with contextlib.suppress(ValueError, OSError):
                    if path.is_absolute():
                        ref = self.chat_images.register(tid, self.chats.get(tid, {}).get("cwd"), raw)
                        if ref:
                            refs.append(ref)
                continue
            key = path.parent.name
            with contextlib.suppress(ValueError, OSError):
                with archive.open(key) as (name, stream):
                    if name == path.name:
                        refs.append(dict(id=key, name=name, size=stream.seek(0, 2)))
        return refs

    def document_index(self, tid):
        try:
            entries, unavailable = self.files(tid).scan()
        except OSError:
            entries, unavailable = [], 1
        return dict(
            files=[
                dict(id=doc.id, name=doc.name, size=size, updated=stamp // 1_000_000_000)
                for doc, size, stamp in entries
            ],
            unavailable=unavailable,
        )

    def documents(self, tid):
        return self.document_index(tid)["files"]

    async def settings(self, tid, fid=""):
        if tid:
            chat = await self.chat(tid)
            opts = await self.adapter.model_options(tid, cwd=chat["cwd"])
        else:
            target = await self.destination(fid)
            opts = await self.adapter.model_options(cwd=target["cwd"])
        mobile = {**opts, "preferences": self.prefs.get(tid, {}) if tid else {}}
        mobile["canPlan"] = bool(opts.get("models"))
        mobile["new_chat_access"] = not tid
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

    def _messages(self, tid, raw, refs):
        messages = []
        for item in raw:
            names: list[str] = []
            images, turn, paths = [], "", []
            if isinstance(item, tuple):
                item, paths, *identity = item
                if identity:
                    turn = identity[0]
                if paths and item.startswith("Вы · "):
                    with contextlib.suppress(ValueError, OSError):
                        images = self.image_refs(tid, paths)
                    for _ in images:
                        item = item.removesuffix("\n[Изображение]")
            if item.startswith("Codex · "):
                text, images = self.chat_images.reply(
                    tid, self.chats.get(tid, {}).get("cwd"), item.removeprefix("Codex · "), paths
                )
                item = "Codex · " + text
            row = short_message(item, names)
            if row["role"] == "bot" and images and names:
                # Prefer the archived copy when a generated image was also attached.
                images = [f for f in images if f["name"] not in names or f["name"] not in refs]
            if not row["text"] and not images:
                continue
            text = row["text"] or tr("Фото", "Photo")
            # Bind a link to the fragment containing its label. Only IDs from this
            # chat's private archive go on the wire, never a path from the transcript.
            links = [(text.find(tr("Файл · ", "File · ") + name), refs.get(name)) for name in names]
            offset = 0
            while offset < len(text):
                end = min(len(text), offset + 4800)
                if end < len(text):
                    split = max(text.rfind("\n", offset + 3000, end), text.rfind(" ", offset + 3000, end))
                    if split >= 0:
                        end = split + 1
                part = dict(role=row["role"], text=text[offset:end], continuation=offset != 0)
                if turn:
                    part["turnId"] = turn
                if offset == 0 and images:
                    part["images"] = images
                if row["role"] == "bot":
                    ids = [key for pos, key in links if offset <= pos < end]
                    part["attachments"] = [key for key in ids if key]
                    if None in ids:
                        part["missing"] = True
                messages.append(part)
                offset = end
        return messages

    async def history(self, tid, token="", force=False):
        self.history_order += 1
        order = self.history_order
        await self.chat(tid)
        revision = self.changes
        cache_key = (tid, language.get())
        index = dict(files=[], unavailable=0)
        if token:
            state = self.cursors.get(token) if isinstance(token, str) else None
            if state is None or state.key != cache_key:
                raise Problem(
                    tr("Страница устарела. Обновите чат.", "Page expired. Refresh the chat."), 409
                )
            cursor, rows, end, refs = state.remote, state.rows, state.end, state.refs
        else:
            cursor, end = None, 0
            cached = self.history_cache.get(cache_key)
            if not force and cached and time.monotonic() - cached[0] < 5:
                older = cached[1]["older"]
                if not older or older in self.cursors:
                    return cached[1]
            index = await asyncio.to_thread(self.document_index, tid)
            # Newest entry first. Multiple saved versions remain selectable on Android.
            refs = {f["name"]: f["id"] for f in reversed(index["files"])}
        if not end:
            raw, cursor = await self.adapter.history_page(tid, cursor, include_images=True)
            rows = await asyncio.to_thread(self._messages, tid, raw, refs)
            end = len(rows)
        # Slice only the 16 rows sent to Android. A retry must not consume the cursor.
        start = max(0, end - 16)
        more = ""
        if start or cursor is not None:
            more = secrets.token_hex(12)
            self.cursors[more] = _HistoryCursor(cache_key, cursor, rows if start else [], start, refs)
            while len(self.cursors) > 80:
                self.cursors.popitem(last=False)
        result = dict(messages=rows[start:end], older=more, **index)
        # A turn can finish while the CLI reads its history. Do not cache that
        # old snapshot over an invalidation or a newer forced read.
        current = self.history_cache.get(cache_key)
        if not token and revision == self.changes and (not current or order > current[2]):
            self.history_cache[cache_key] = (time.monotonic(), result, order)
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
