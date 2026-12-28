"""Group local threads using Codex Desktop's project membership and display order."""

import json
import os
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

from .lang import tr


@dataclass
class Folder:
    label: str
    cwd: str | None
    chats: list[dict] = field(default_factory=list)
    project_id: str | None = None


def _desktop_state(home):
    for name in (".codex-global-state.json", ".codex-global-state.json.bak"):
        try:
            with (home / name).open() as source:
                value = json.load(source)
            if isinstance(value, dict):
                return value
        except (OSError, ValueError):
            pass
    return {}


def _dir(path):
    if not isinstance(path, str) or not os.path.isabs(path):
        return None
    return Path(os.path.normpath(path))


def _project_for_directory(cwd, roots):
    # Several projects can share a secondary root. Prefer the closest root,
    # then the project for which it is primary. Leave genuine ties unassigned.
    ranks = {}
    for root, primary, pid in roots:
        if cwd.is_relative_to(root):
            ranks[pid] = max(ranks.get(pid, (0, False)), (len(root.parts), primary))
    if not ranks:
        return None
    best = max(ranks.values())
    matches = [pid for pid, rank in ranks.items() if rank == best]
    return matches[0] if len(matches) == 1 else None


def codex_folders(chats, assignments=None):
    """Keep the input recency order within each folder. Read no message contents."""
    home = Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex").expanduser()
    state = _desktop_state(home)
    projects = state.get("local-projects") or {}
    order = state.get("project-order") or []
    # The desktop still writes legacy IDs, while the app-server returns newer IDs.
    migrated = (state.get("app-server-project-id-by-legacy-project-id-by-host") or {}).get(
        f"local:{home}", {}
    )
    folders = {}
    roots = []
    for pid in dict.fromkeys([*order, *projects]):
        project = projects.get(pid)
        if not isinstance(project, dict):
            continue
        paths = [path for raw in project.get("rootPaths", []) if (path := _dir(raw))]
        primary = paths[0] if paths else None
        label = project.get("name") or (primary.name if primary else str(pid))
        key = migrated.get(pid, pid)
        folders[key] = Folder(label, str(primary) if primary else None, project_id=key)
        for i, path in enumerate(dict.fromkeys(paths)):
            roots.append((path, i == 0, key))

    desktop = state.get("thread-project-assignments") or {}
    projectless = set(state.get("projectless-thread-ids") or [])
    loose = Folder(tr("Без проекта", "No project"), None)
    by_cwd = {}
    saved_assignments = assignments or {}
    for chat in chats:
        sid = chat["id"]
        assignment = desktop.get(sid) or {}
        if sid in projectless:
            loose.chats.append(chat)
            continue
        # A move in the desktop sidebar takes precedence over the project ID
        # recorded when the chat was originally created.
        legacy = assignment.get("projectId") if assignment.get("projectKind") == "local" else None
        key = migrated.get(legacy, legacy)
        if key not in folders:
            native = chat.get("project_id")
            key = migrated.get(native, native)
        if key not in folders:
            saved = saved_assignments.get(sid)
            key = migrated.get(saved, saved)
        cwd = _dir(chat.get("cwd"))
        if key not in folders and cwd and folders:
            key = _project_for_directory(cwd, roots)
        if key in folders:
            folders[key].chats.append(chat)
        elif cwd and not folders:
            if cwd not in by_cwd:
                by_cwd[cwd] = Folder(cwd.name or str(cwd), str(cwd))
            by_cwd[cwd].chats.append(chat)
        else:
            loose.chats.append(chat)

    counts = Counter(f.label for f in by_cwd.values())
    for folder in by_cwd.values():
        if counts[folder.label] > 1:
            folder.label = folder.cwd
    result = [*folders.values(), *by_cwd.values()]
    if loose.chats:
        result.append(loose)
    return result
