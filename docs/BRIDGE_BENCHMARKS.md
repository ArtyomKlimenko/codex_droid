# Bridge benchmarks

These local tests use generated chat records, temporary directories and loopback HTTPS. Run them from the repository root with the desktop dependencies installed. No Codex account, Android device or model calls are needed.

```bash
python -m scripts.benchmark_projects
python -m scripts.benchmark_history --messages 12000 --runs 7
python -m scripts.benchmark_bridge --jobs-only --contention
python -m scripts.benchmark_bridge --delay 45
```

For a comparison, export the two revisions into separate temporary directories and copy the same three benchmark scripts into each export. Use the same Python environment, path depth and storage. Each script checks its output. Run Python with assertions enabled.

## Results on Linux with CPython 3.13.5

The baseline is `v1.5.0` (`1dccfc3`). The second column of measurements uses the 1.5.1 bridge changes. Timings depend on the machine, filesystem and scheduling. Use the invariants below to judge correctness.

| Workload | 1.5.0 | 1.5.1 |
| --- | ---: | ---: |
| Group 12,000 chats with 50 recurring working directories | 15,975 ms | 103 ms |
| Group 12,000 chats with distinct working directories | 17,369 ms | 108 ms |
| Scroll 12,000 history rows, 750 phone pages | 55.84 ms | 26.78 ms |
| Peak additional allocations while scrolling | 7,267.6 KiB | 25.2 KiB |
| Largest event-loop delay per 250 ms SQLite lock, median of five trials | 320.88 ms | 1.06 ms |
| Time for the request waiting on that lock | 330.88 ms | 336.78 ms |

**Project grouping.** The fixture supplies 50 projects with a private primary directory and one shared secondary directory. Each chat lacks an explicit project ID. The script checks the exact membership and order of each folder over five runs and reports the median. Indexing the roots once lets the bridge check the ancestors of each working directory. When the closest root has several equal owners the chat stays unassigned. Explicit assignments and manual moves still take precedence over directory matching. The measurement excludes fetching the catalog from Desktop.

**History.** The fixture builds one unusually large CLI response, then scrolls through it in groups of 16. The median of seven runs includes row verification. Python's `tracemalloc` starts after the first page, so the memory figure measures the extra cost of scrolling and retaining retry cursors. The original messages are already in memory. Each cursor now holds a position in the same list. A replay must return the same messages and attachment IDs. The benchmark checks the transition to the preceding CLI page as well.

**SQLite contention.** The benchmark holds an exclusive lock on its own temporary pairing database and requests a sync. A concurrent timer measures the delay beyond its usual 10 ms interval. Access still waits for the database. Other work can proceed while the check runs in a worker thread. Without the artificial lock, a six-job sample gave median sync times of 1.97 ms and 1.95 ms across 50 reads. Small differences here are within normal run-to-run variation.

## Transfer recovery

A 6 MiB file is downloaded over loopback with 45 ms of simulated latency per request, three ranges in flight and one deliberate disconnect. The benchmark verifies the content digest after reassembly. One run with the updated bridge gave the following results.

| Mode | Requests without a cut | Requests with a cut | Repeated payload | Time with a cut |
| --- | ---: | ---: | ---: | ---: |
| Whole file | 1 | 2 | 3,145,728 B | 0.41 s |
| 11 KiB | 559 | 560 | 11,264 B | 11.55 s |
| 64 KiB | 96 | 97 | 32,768 B | 2.22 s |
| 256 KiB | 24 | 25 | 147,456 B | 0.77 s |

The whole-file mode was fastest on this link. Its interrupted download repeated half the file. The 256 KiB default keeps the request count low while bounding the bytes repeated on a disconnect. The smaller options remain available. This test does not model radio throughput, battery use, Android rendering or a real relay.
