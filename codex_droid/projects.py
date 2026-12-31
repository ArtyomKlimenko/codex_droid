"""Group local threads using Codex Desktop's project membership and display order."""

import json
import os
import sqlite3
from collections import Counter
from contextlib import closing, suppress
from dataclasses import dataclass, field
from itertools import chain
from pathlib import Path

from .lang import tr


@dataclass
class Folder:
    label: str
    cwd: str | None
    chats: list[dict] = field(default_factory=list)
    project_id: str | None = None


_SIDEBAR_KEYS = {
    "local-projects": dict,
    "project-order": list,
    "thread-project-assignments": dict,
    "projectless-thread-ids": list,
    "app-server-project-id-by-legacy-project-id-by-host": dict,
}


def _desktop_state(home):
    # Current Desktop keeps sidebar moves here even when thread/list returns
    # projectId=null. Its old JSON snapshot can be weeks behind. Read only the
    # global project fields in a single snapshot, without opening a writer.
    path = home / ".codex-global-state.sqlite"
    if path.is_file():
        with suppress(sqlite3.Error, OSError):
            uri = path.absolute().as_uri() + "?mode=ro"
            with closing(sqlite3.connect(uri, uri=True, timeout=0.15)) as db:
                placeholders = ",".join("?" for _ in _SIDEBAR_KEYS)
                state: dict[str, dict | list] = {}
                for key, raw in db.execute(
                    f"SELECT key, value FROM settings WHERE scope='global' AND key IN ({placeholders})",
                    tuple(_SIDEBAR_KEYS),
                ):
                    with suppress(TypeError, ValueError):
                        value = json.loads(raw)
                        if isinstance(value, _SIDEBAR_KEYS[key]):
                            state[key] = value
                if state:
                    return state
    # Older Desktop versions have only JSON. Never merge deleted projects or
    # stale assignments from that file into a current SQLite snapshot.
    for name in (".codex-global-state.json", ".codex-global-state.json.bak"):
        try:
            with (home / name).open() as source:
                value = json.load(source)
            if isinstance(value, dict):
                return {k: value[k] for k, kind in _SIDEBAR_KEYS.items() if isinstance(value.get(k), kind)}
        except (OSError, ValueError):
            pass
    return {}


def _dir(path: object) -> Path | None:
    if not isinstance(path, str) or not os.path.isabs(path):
        return None
    return Path(os.path.normpath(path))


def _owner(candidates: dict[str, bool]) -> str | None:
    """Prefer a unique primary project. Preserve ambiguous roots in the index."""
    best = [pid for pid, primary in candidates.items() if primary] or list(candidates)
    return best[0] if len(best) == 1 else None


def codex_folders(chats, assignments=None, server_projects=()):
    """Keep the input recency order within each folder. Read no message contents."""
    home = Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex").expanduser()
    state = _desktop_state(home)
    projects = state.get("local-projects") or {}
    order = state.get("project-order") or []
    # The desktop still writes legacy IDs, while the app-server returns newer IDs.
    migrated = (state.get("app-server-project-id-by-legacy-project-id-by-host") or {}).get(
        f"local:{home}", {}
    )
    if not isinstance(migrated, dict):
        migrated = {}
    migrated = {k: v for k, v in migrated.items() if isinstance(v, str) and v}
    # project/list owns the current name, position, roots and ID. Recent Desktop
    # versions leave the old sidebar file in place without adding newer projects.
    catalog: dict[str, tuple[object, object]] = {}
    for project in server_projects:
        if not isinstance(project, dict) or not isinstance(project.get("id"), str) or not project["id"]:
            continue
        roots = project.get("roots")
        paths = (
            [root.get("path") for root in roots if isinstance(root, dict)]
            if isinstance(roots, (list, tuple))
            else []
        )
        catalog[project["id"]] = (project.get("name"), paths)
    native_ids = set(catalog)
    if not native_ids:
        for pid in dict.fromkeys(p for p in [*order, *projects] if isinstance(p, str) and p):
            project = projects.get(pid)
            if not isinstance(project, dict):
                continue
            key = migrated.get(pid, pid)
            catalog.setdefault(key, (project.get("name"), project.get("rootPaths")))

    folders = {}
    candidates: dict[Path, dict[str, bool]] = {}
    for key, (name, raw_paths) in catalog.items():
        directories = [p for raw in raw_paths if (p := _dir(raw))] if isinstance(raw_paths, list) else []
        primary = directories[0] if directories else None
        label = name if isinstance(name, str) and name else (primary.name if primary else str(key))
        folders[key] = Folder(label, str(primary) if primary else None, project_id=key)
        for path in directories:
            candidates.setdefault(path, {})[key] = path == primary
    owners = {path: _owner(options) for path, options in candidates.items()}

    desktop = state.get("thread-project-assignments") or {}
    projectless = {tid for tid in state.get("projectless-thread-ids", []) if isinstance(tid, str)}
    loose = Folder(tr("Без проекта", "No project"), None)
    by_cwd = {}
    saved_assignments = assignments or {}
    for chat in chats:
        sid = chat["id"]
        native = chat.get("project_id")
        if isinstance(native, str) and native in native_ids:
            folders[native].chats.append(chat)
            continue
        if sid in projectless:
            loose.chats.append(chat)
            continue
        # On legacy profiles the sidebar records moves made after thread creation.
        assignment = desktop.get(sid)
        legacy = None
        if isinstance(assignment, dict) and assignment.get("projectKind") == "local":
            legacy = assignment.get("projectId")
        target = None
        for source in (legacy, native, saved_assignments.get(sid)):
            if isinstance(source, str):
                target = folders.get(migrated.get(source, source))
                if target is not None:
                    break
        if target is not None:
            target.chats.append(chat)
            continue

        # Look up ancestors from nearest to farthest, independent of the number of projects.
        # A tie at the closest root must not fall through to a parent or a new CLI folder.
        cwd = _dir(chat.get("cwd"))
        root = (
            next((p for p in chain((cwd,), cwd.parents) if p in owners), None) if cwd and owners else None
        )
        if root is not None:
            owner = owners[root]
            (folders[owner] if owner is not None else loose).chats.append(chat)
        elif cwd and not native_ids:
            # A CLI-only profile may have no project catalog. Once the server
            # supplies one, unrelated working directories aren't extra projects.
            if cwd not in by_cwd:
                by_cwd[cwd] = Folder(cwd.name or str(cwd), str(cwd))
            by_cwd[cwd].chats.append(chat)
        else:
            loose.chats.append(chat)

    counts = Counter(f.label for f in by_cwd.values())
    for folder in by_cwd.values():
        if counts[folder.label] > 1 and folder.cwd:
            folder.label = folder.cwd
    result = [*folders.values(), *by_cwd.values()]
    if loose.chats:
        result.append(loose)
    return result
