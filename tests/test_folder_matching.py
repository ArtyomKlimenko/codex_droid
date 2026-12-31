"""Fast offline project-matching checks for contributors without a bridge installation."""

import unittest
from pathlib import Path
from unittest.mock import patch

from codex_droid.projects import codex_folders


class FolderMatching(unittest.TestCase):
    def setUp(self):
        # No filesystem access to Desktop, including when a real profile is open.
        self.sidebar = self.enterContext(patch("codex_droid.projects._desktop_state", return_value={}))
        self.repo = Path("/workspace/repo")
        self.start = Path("/workspace/start")

    def test_manual_move_beats_a_saved_assignment_and_directory_matching(self):
        self.sidebar.return_value = {
            "thread-project-assignments": {"moved": {"projectKind": "local", "projectId": "empty"}},
            "projectless-thread-ids": ["loose"],
        }
        projects = [
            dict(id="repo", name="Repo", roots=[dict(path=str(self.repo))]),
            dict(id="empty", name="Other", roots=[]),
        ]
        chats = [dict(id=tid, cwd=str(self.repo)) for tid in ("moved", "loose", "local")]
        repo, other, loose = codex_folders(chats, {"moved": "repo"}, projects)
        self.assertEqual(repo.chats, chats[2:])
        self.assertEqual(other.chats, chats[:1])
        self.assertEqual(loose.chats, chats[1:2])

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
        self.sidebar.return_value = {
            "local-projects": {pid: {"name": pid, "rootPaths": [str(self.repo)]} for pid in ("one", "two")},
        }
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
