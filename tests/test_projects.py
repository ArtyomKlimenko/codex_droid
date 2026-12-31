"""Desktop project migration, fallback and folder selection on a disposable profile."""

import json
import os
import sqlite3
import tempfile
import unittest
from contextlib import asynccontextmanager, closing
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from codex_droid.codex_adapter import RpcError
from codex_droid.library import Library
from codex_droid.projects import codex_folders


def mock_connection(call):
    @asynccontextmanager
    async def connection(_):
        yield SimpleNamespace(call=call)

    return patch("codex_droid.codex_adapter._connection", connection)


class ProjectDiscovery(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.repo = self.root / "codex_droid"
        self.repo.mkdir()
        self.start = self.root / "start"
        self.start.mkdir()
        scope = patch.dict(os.environ, {"CODEX_HOME": str(self.root)})
        scope.start()
        self.addCleanup(scope.stop)
        self.state = {
            "local-projects": {"old": {"name": "Legacy", "rootPaths": [str(self.start)]}},
            "app-server-project-id-by-legacy-project-id-by-host": {f"local:{self.root}": {"old": "new"}},
            "thread-project-assignments": {"moved": {"projectKind": "local", "projectId": "old"}},
            "projectless-thread-ids": ["loose"],
        }
        (self.root / ".codex-global-state.json").write_text(json.dumps(self.state))

    def sidebar(self, state):
        path = self.root / ".codex-global-state.sqlite"
        with closing(sqlite3.connect(path)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS settings(scope TEXT, key TEXT, value TEXT)")
            db.execute("DELETE FROM settings")
            for key, value in state.items():
                db.execute("INSERT INTO settings VALUES ('global',?,?)", (key, json.dumps(value)))
            # Unrelated account settings must not override local project membership.
            db.execute("INSERT INTO settings VALUES ('other','local-projects','{}')")
        return path

    async def test_sqlite_desktop_moves_override_old_json_paths_and_shared_roots(self):
        # On Desktop the current project/list can return a complete roster while
        # thread/list reports null projectId on every thread. The JSON file stays stale.
        other = self.root / "other"
        other.mkdir()
        shared = self.root / "shared"
        shared.mkdir()
        rows = [
            dict(id="moved", cwd=str(self.start), projectId=None),
            dict(id="shared", cwd=str(shared), projectId=None),
            dict(id="mobile", cwd=str(self.repo), projectId=None),
            dict(id="loose", cwd=str(self.repo), projectId=None),
            dict(id="outside", cwd=str(other), projectId=None),
        ]
        projects = [
            dict(id="droid", name="Droid", roots=[dict(path=str(self.repo)), dict(path=str(shared))]),
            dict(id="new", name="Renamed", roots=[dict(path=str(self.start)), dict(path=str(shared))]),
        ]
        state = {
            "local-projects": {
                "old": {"name": "Legacy", "rootPaths": [str(self.start)]},
                "desktop": {"name": "Droid", "rootPaths": [str(self.repo)]},
            },
            "app-server-project-id-by-legacy-project-id-by-host": {
                f"local:{self.root}": {"old": "new", "desktop": "droid"}
            },
            "thread-project-assignments": {
                tid: {"projectKind": "local", "projectId": "desktop"} for tid in ("moved", "shared")
            },
            "projectless-thread-ids": ["loose"],
        }
        db = self.sidebar(state)
        before = db.read_bytes()

        async def call(method, params):
            return dict(data=rows if method == "thread/list" else projects)

        lib = Library(self.root, workspace=self.start)
        with mock_connection(call):
            page = await lib.home(options={"pageSize": 1})
            self.assertEqual([f["title"] for f in page["folders"]], ["Droid", "Renamed", "Без проекта"])
            self.assertEqual([f["count"] for f in page["folders"]], [3, 0, 2])
            fid = page["folders"][0]["id"]
            selected = await lib.home(options={"pageSize": 20, "folder": fid})
            self.assertEqual([c["id"] for c in selected["chats"]], ["moved", "shared", "mobile"])
            self.assertEqual(await lib.destination(fid), dict(cwd=str(self.repo), project_id="droid"))
            self.assertEqual(before, db.read_bytes())
            state["thread-project-assignments"]["moved"]["projectId"] = "old"
            self.sidebar(state)
            lib.invalidate("moved")
            changed = await lib.home(force=True)
            self.assertEqual([f["count"] for f in changed["folders"]], [2, 1, 2])

    def test_sqlite_only_empty_projects_and_deleted_legacy_folder(self):
        db = self.sidebar(
            {
                "local-projects": {
                    "added": {"name": "Fresh", "rootPaths": [str(self.repo)]},
                    "empty": {"name": "Empty", "rootPaths": [str(self.start)]},
                },
                "project-order": ["empty", "added"],
            }
        )
        self.assertEqual([f.label for f in codex_folders([])], ["Empty", "Fresh"])
        self.sidebar({"local-projects": {}, "project-order": []})
        self.assertEqual(codex_folders([]), [])
        db.write_bytes(b"not sqlite")
        self.assertEqual([f.label for f in codex_folders([])], ["Legacy"])

    def test_sqlite_skips_an_invalid_setting_and_handles_legacy_migration(self):
        db = self.sidebar(self.state)
        with closing(sqlite3.connect(db)) as con, con:
            con.execute("INSERT INTO settings VALUES ('global','project-order','not json')")
        (self.root / ".codex-global-state.json").unlink()
        project = dict(id="new", name="Renamed", roots=[dict(path=str(self.start))])
        folders = codex_folders([dict(id="moved", cwd=str(self.repo))], server_projects=[project])
        self.assertEqual([(f.label, len(f.chats)) for f in folders], [("Renamed", 1)])

    def test_native_catalog_does_not_resurrect_removed_projects_from_stale_json(self):
        project = dict(id="droid", name="Current", roots=[dict(path=str(self.repo))])
        folders = codex_folders([dict(id="moved", cwd=str(self.repo))], server_projects=[project])
        self.assertEqual([(f.label, len(f.chats)) for f in folders], [("Current", 1)])

    async def test_unfinished_project_list_uses_desktop_instead_of_partial_results(self):
        self.sidebar(self.state)

        async def call(method, params):
            if method == "thread/list":
                return dict(data=[dict(id="moved", cwd=str(self.repo))])
            if params["cursor"]:
                raise RpcError("interrupted page")
            return dict(data=[dict(id="only-one", name="Incomplete", roots=[])], nextCursor="next")

        with mock_connection(call):
            page = await Library(self.root, workspace=self.start).home()
            self.assertEqual([(f["title"], f["count"]) for f in page["folders"]], [("Legacy", 1)])

    async def test_interrupted_thread_catalog_preserves_last_good_snapshot(self):
        lib = Library(self.root, workspace=self.start)
        calls = []

        async def call(method, params):
            if method == "project/list":
                return dict(data=[])
            calls.append(params["cursor"])
            if len(calls) == 1:
                return dict(data=[dict(id="moved", cwd=str(self.repo))])
            if len(calls) > 3:
                self.fail("Repeated a cursor")
            return dict(data=[dict(id="partial", cwd=str(self.start))], nextCursor="same")

        with mock_connection(call):
            before = await lib.home()
            lib.invalidate("moved")
            with self.assertRaises(RpcError):
                await lib.home()
            self.assertEqual(calls, [None, None, "same"])
            self.assertEqual(list(lib.chats), ["moved"])
            self.assertEqual(before["chats"][0]["folder"], next(iter(lib.folders)))

    def test_partial_sidebar_values_do_not_hide_valid_threads(self):
        self.sidebar(
            {
                "local-projects": {
                    "normal": {"name": "Good", "rootPaths": [str(self.repo)]},
                    "empty": {"name": "Empty", "rootPaths": None},
                },
                "project-order": [{}, "normal"],
                "app-server-project-id-by-legacy-project-id-by-host": {f"local:{self.root}": None},
                "projectless-thread-ids": [None, {}],
                "thread-project-assignments": {"moved": "unknown"},
            }
        )
        folders = codex_folders([dict(id="moved", cwd=str(self.repo))])
        self.assertEqual([(f.label, len(f.chats)) for f in folders], [("Good", 1), ("Empty", 0)])

    async def test_native_pages_include_empty_updated_and_moved_projects(self):
        cursors = []

        async def call(method, params):
            if method == "thread/list":
                return dict(
                    data=[
                        dict(id="moved", cwd=str(self.start), projectId="droid"),
                        dict(id="in-subdir", cwd=str(self.repo / "android")),
                        dict(id="loose", cwd=str(self.repo)),
                    ]
                )
            self.assertEqual(method, "project/list")
            cursors.append(params["cursor"])
            if not params["cursor"]:
                return dict(
                    data=[dict(id="new", name="Renamed", roots=[dict(path=str(self.start))])],
                    nextCursor="next",
                )
            return dict(data=[dict(id="droid", name="Codex Droid", roots=[dict(path=str(self.repo))])])

        lib = Library(self.root, workspace=self.start)
        with mock_connection(call):
            page = await lib.home(options={"pageSize": 1})
            self.assertEqual(cursors, [None, "next"])
            renamed, droid, loose = page["folders"]
            self.assertEqual([renamed["title"], droid["title"]], ["Renamed", "Codex Droid"])
            self.assertEqual([renamed["count"], droid["count"], loose["count"]], [0, 2, 1])
            self.assertFalse(loose["create"])
            self.assertNotIn(str(self.root), json.dumps(page))
            selected = await lib.home(options={"pageSize": 30, "folder": droid["id"]})
            self.assertEqual({row["id"] for row in selected["chats"]}, {"moved", "in-subdir"})
            self.assertEqual(
                await lib.destination(droid["id"]), dict(cwd=str(self.repo), project_id="droid")
            )

    async def test_old_server_keeps_sidebar_and_unmatched_directories(self):
        async def call(method, params):
            if method == "thread/list":
                return dict(data=[dict(id="local", cwd=str(self.repo), projectId="missing")])
            raise RpcError("Method not found")

        lib = Library(self.root, workspace=self.start)
        with mock_connection(call):
            page = await lib.home()
            old, fallback = page["folders"]
            self.assertEqual([old["title"], fallback["title"]], ["Legacy", "codex_droid"])
            self.assertEqual(page["chats"][0]["folder"], fallback["id"])
            self.assertEqual(
                await lib.destination(fallback["id"]), dict(cwd=str(self.repo), project_id=None)
            )

    def test_shared_secondary_root_keeps_ambiguous_chats_unassigned(self):
        projects = [
            dict(id=pid, name=pid, roots=[dict(path=str(self.root / pid)), dict(path=str(self.repo))])
            for pid in ("a", "b")
        ]
        folders = codex_folders([dict(id="shared", cwd=str(self.repo))], server_projects=projects)
        self.assertIsNone(folders[-1].cwd)
        self.assertEqual([c["id"] for c in folders[-1].chats], ["shared"])

    def test_closest_root_wins_then_primary_and_ties_never_fall_back_to_parent(self):
        nested = self.repo / "tools"
        shared = nested / "shared"
        paths = {
            "parent": [self.repo, nested],
            "tools": [nested, nested, shared],
            "other": [self.start, shared],
        }
        chats = [
            dict(id="parent-chat", cwd=str(self.repo)),
            dict(id="at-root", cwd=str(nested)),
            dict(id="below-root", cwd=str(nested / "src")),
            dict(id="ambiguous", cwd=str(shared / "work")),
            dict(id="sibling", cwd=str(self.repo) + "-elsewhere"),
        ]
        projects = [
            dict(id=pid, name=pid, roots=[dict(path=str(path)) for path in roots])
            for pid, roots in paths.items()
        ]
        for order in (projects, projects[::-1]):
            folders = codex_folders(chats, server_projects=order)
            self.assertEqual(
                {f.project_id: [chat["id"] for chat in f.chats] for f in folders},
                {
                    "parent": ["parent-chat"],
                    "tools": ["at-root", "below-root"],
                    "other": [],
                    None: ["ambiguous", "sibling"],
                },
            )

    def test_legacy_tie_is_distinct_from_a_new_cli_folder(self):
        self.sidebar(
            {
                "local-projects": {
                    pid: {"name": pid, "rootPaths": [str(self.repo)]} for pid in ("one", "two")
                },
            }
        )
        chats = [dict(id="clash", cwd=str(self.repo / "src")), dict(id="cli", cwd=str(self.start))]
        one, two, cli, loose = codex_folders(chats)
        self.assertEqual((one.chats, two.chats), ([], []))
        self.assertEqual(cli.cwd, str(self.start))
        self.assertEqual(cli.chats, chats[1:])
        self.assertIsNone(loose.cwd)
        self.assertEqual(loose.chats, chats[:1])

    def test_malformed_optional_project_fields_keep_other_projects_visible(self):
        projects = [
            dict(id="empty", name="Empty", roots=3),
            dict(id="repo", name="Repo", roots=[dict(path=str(self.repo))]),
        ]
        chat = dict(id="chat", cwd=str(self.repo), project_id=[])
        empty, repo = codex_folders([chat], assignments={"chat": {}}, server_projects=projects)
        self.assertEqual(empty.chats, [])
        self.assertIsNone(empty.cwd)
        self.assertEqual(repo.chats, [chat])
