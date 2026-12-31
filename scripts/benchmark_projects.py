"""Measure project grouping without reading a real Desktop profile or calling Codex."""

import json
import os
import statistics
import tempfile
import time
from pathlib import Path
from unittest.mock import patch

from codex_droid.projects import codex_folders


def measure(root: Path, unique: bool) -> None:
    projects = [
        dict(
            id=str(i),
            name=f"Project {i}",
            roots=[dict(path=str(root / str(i))), dict(path=str(root / "shared"))],
        )
        for i in range(50)
    ]
    chats = [
        dict(id=str(i), cwd=str(root / str(i % 50) / (str(i) if unique else "src"))) for i in range(12000)
    ]
    times = []
    for _ in range(5):
        start = time.perf_counter()
        folders = codex_folders(chats, server_projects=projects)
        times.append((time.perf_counter() - start) * 1000)
        if len(folders) != len(projects) or any(
            folder.project_id != str(i) or folder.chats != chats[i::50] for i, folder in enumerate(folders)
        ):
            raise RuntimeError("Missing or reordered chats")
    print(
        json.dumps(
            dict(
                projects=len(projects),
                chats=len(chats),
                unique_directories=unique,
                runs=len(times),
                median_ms=round(statistics.median(times), 2),
            )
        ),
        flush=True,
    )


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, CODEX_HOME=tmp):
        for unique in (False, True):
            measure(Path(tmp), unique)
