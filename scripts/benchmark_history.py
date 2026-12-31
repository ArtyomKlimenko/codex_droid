"""Measure scrolling within a single large CLI response, using only synthetic rows."""

import argparse
import asyncio
import json
import os
import statistics
import tempfile
import time
import tracemalloc
from pathlib import Path
from unittest.mock import patch

from codex_droid.library import Library
from tests.fixture import Fake


async def scroll(root: Path, count: int) -> tuple[float, int, int]:
    adapter = Fake(root)
    tid = "mobile0"
    adapter.history[tid] = [f"Codex · {i}" for i in range(count)]
    library = Library(root, adapter, workspace=root)
    # The first response already contains the cost of formatting all CLI messages.
    # Measure only the subsequent phone requests, including retained retry cursors.
    page = await library.history(tid)
    end = count
    pages = 0
    tracemalloc.start()
    start = time.perf_counter()
    try:
        while end:
            begin = max(0, end - 16)
            if [row["text"] for row in page["messages"]] != [str(i) for i in range(begin, end)]:
                raise RuntimeError("Missing or reordered history")
            if not page["older"]:
                raise RuntimeError("Lost continuation to the previous CLI page")
            end = begin
            pages += 1
            if end:
                page = await library.history(tid, page["older"])
        elapsed = (time.perf_counter() - start) * 1000
        peak = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()
    # Check that scrolling crossed the boundary exactly once.
    previous = await library.history(tid, page["older"])
    if previous["older"] or previous["messages"][0]["text"] != "Первое сообщение":
        raise RuntimeError("Unexpected older page")
    return elapsed, peak, pages


async def main(count: int, runs: int) -> None:
    with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ):
        results = [await scroll(Path(tmp), count) for _ in range(runs)]
    print(
        json.dumps(
            dict(
                messages=count,
                pages=results[0][2],
                runs=runs,
                median_ms=round(statistics.median(r[0] for r in results), 2),
                median_peak_kib=round(statistics.median(r[1] for r in results) / 1024, 1),
            )
        )
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--messages", type=int, default=12000)
    parser.add_argument("--runs", type=int, default=5)
    options = parser.parse_args()
    if options.messages < 1 or options.runs < 1:
        parser.error("--messages and --runs must be positive")
    asyncio.run(main(options.messages, options.runs))
