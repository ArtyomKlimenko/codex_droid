"""Local-only transfer and job benchmarks. Run as python -m scripts.benchmark_bridge."""

import argparse
import asyncio
import hashlib
import io
import json
import os
import secrets
import sqlite3
import statistics
import tempfile
import time
import tracemalloc
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from aiohttp import ClientError, ClientSession, Fingerprint, TCPConnector, web
from cryptography.hazmat.primitives import hashes

from codex_droid.identity import identity, tls_context
from codex_droid.wire import BLOCK_HEADER, BLOCKS, MOBILE, OFFSET, TOTAL
from tests.fixture import make

SIZE = 6 * 1024**2
HOST = "127.0.0.1"


def summary(data):
    return dict(
        samples=len(data),
        median_ms=round(statistics.median(data), 2),
        p95_ms=round(sorted(data)[int(0.95 * (len(data) - 1))], 2),
        max_ms=round(max(data), 2),
    )


async def exercise_jobs(post, jobs):
    writes, reads, delays = [], [], []
    original = jobs.save

    def write(job):
        start = time.monotonic()
        original(job)
        writes.append((time.monotonic() - start) * 1000)

    async def pulse():
        while True:
            start = time.monotonic()
            await asyncio.sleep(0.01)
            delays.append(max(0, (time.monotonic() - start) * 1000 - 10))

    async def progress():
        for i in range(25):
            for job in list(jobs.live.values()):
                jobs.progress(job, f"step {i}")
            await asyncio.sleep(0.05)

    jobs.save = write
    tick = asyncio.create_task(pulse())
    try:
        for index in range(6):
            await jobs.start(dict(id=secrets.token_hex(16), chat=f"mobile{index}", text="slow"))
        assert len(jobs.live) == 6
        work = asyncio.create_task(progress())
        for _ in range(50):
            start = time.monotonic()
            async with post("sync", {}) as res:
                assert res.status == 200 and len((await res.json())["jobs"]) == 6
            reads.append((time.monotonic() - start) * 1000)
            await asyncio.sleep(0.025)
        await work
        print(
            json.dumps(dict(jobs=6, sync=summary(reads), loop_lag=summary(delays), sqlite=summary(writes)))
        )
    finally:
        tick.cancel()
        await asyncio.gather(tick, return_exceptions=True)
        for key in list(jobs.tasks):
            jobs.stop(key)
        await asyncio.gather(*list(jobs.tasks.values()), return_exceptions=True)
        jobs.save = original


async def pairing_contention(post, database):
    """Compare request latency with event-loop lag during a synthetic SQLite lock."""
    loop = asyncio.get_running_loop()
    reads, delays = [], []

    def hold(ready):
        with closing(sqlite3.connect(database)) as db:
            db.execute("BEGIN EXCLUSIVE")
            loop.call_soon_threadsafe(ready.set)
            time.sleep(0.25)
            db.rollback()

    async def read():
        async with post("sync", {}) as res:
            if res.status != 200 or "jobs" not in await res.json():
                raise RuntimeError("The bridge did not resume after the lock was released")

    for _ in range(5):
        ready = asyncio.Event()
        async with asyncio.TaskGroup() as group:
            group.create_task(asyncio.to_thread(hold, ready))
            await asyncio.wait_for(ready.wait(), 2)
            start = previous = loop.time()
            task = group.create_task(read())
            lag = 0.0
            while not task.done():
                await asyncio.sleep(0.01)
                now = loop.time()
                lag = max(lag, (now - previous) * 1000 - 10)
                previous = now
            reads.append((loop.time() - start) * 1000)
            delays.append(lag)
    print(json.dumps(dict(lock_ms=250, sync=summary(reads), max_loop_lag=summary(delays))))


async def transfer(post, document, size, delay, drop):
    """Three in-flight ranges. Drop one real connection after reading half a range."""
    step = size or SIZE
    headers = {MOBILE: "1", BLOCK_HEADER: str(size)} if size else {}
    args = dict(chat="mobile0", file=document.id)
    requests = wasted = 0
    digest = hashlib.sha256(("mobile0\0" + document.name + "\0").encode())
    target = (SIZE // 2 // step) * step

    async def part(start):
        nonlocal requests, wasted, digest
        for attempt in range(3):
            requests += 1
            if delay:
                await asyncio.sleep(delay / 1000)
            body = {**args, "offset": start} if size else args
            try:
                async with post("download", body, headers) as res:
                    assert res.status == 200
                    if size:
                        assert int(res.headers[TOTAL]) == SIZE and int(res.headers[OFFSET]) == start
                        assert int(res.headers[BLOCK_HEADER]) == size
                    data = bytearray()
                    stream = digest.copy()
                    received = 0
                    async for chunk in res.content.iter_chunked(32768):
                        if size:
                            data.extend(chunk)
                        else:
                            stream.update(chunk)
                        received += len(chunk)
                        if drop and start == target and attempt == 0 and received >= step // 2:
                            res.close()
                            wasted += received
                            raise ConnectionResetError()
                    assert received == min(step, SIZE - start)
                    if not size:
                        digest = stream
                    return data
            except (ClientError, OSError):
                if attempt == 2:
                    raise
                await asyncio.sleep(0.25 * (attempt + 1))

    start = time.monotonic()
    tracemalloc.start()
    try:
        # Keep new requests flowing as ranges finish, writing bytes in offset order.
        queue = []
        for pos in range(0, SIZE, step):
            queue.append(asyncio.create_task(part(pos)))
            if len(queue) == 3:
                digest.update(await queue.pop(0))
        for pending in queue:
            digest.update(await pending)
        peak = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()
    assert digest.hexdigest()[:32] == document.id
    print(
        json.dumps(
            dict(
                block=size,
                delay_ms=delay,
                cut=drop,
                requests=requests,
                reread_bytes=wasted,
                seconds=round(time.monotonic() - start, 3),
                peak_kib=round(peak / 1024),
            )
        ),
        flush=True,
    )


async def run(root, options):
    cert = identity(root, HOST)
    service = make(root, delay=0.01)
    key = secrets.token_hex(32)
    assert service.pairing.enroll(service.pairing.issue(), key)
    document = service.lib.files("mobile0").save("bench.bin", io.BytesIO(bytes(range(256)) * (SIZE // 256)))
    await service.lib.refresh()
    runner = web.AppRunner(service.app(), access_log=None, handler_cancellation=True)
    await runner.setup()
    try:
        await web.TCPSite(runner, HOST, 0, ssl_context=tls_context(root)).start()
        base = f"https://{HOST}:{runner.addresses[0][1]}/v1/"
        pin = Fingerprint(cert.fingerprint(hashes.SHA256()))
        async with ClientSession(connector=TCPConnector(ssl=pin, limit=3)) as client:

            def post(op, data, headers=None):
                return client.post(
                    base + op, json=data, headers={"Authorization": "Bearer " + key, **(headers or {})}
                )

            await exercise_jobs(post, service.jobs)
            if options.contention:
                await pairing_contention(post, service.pairing.path)
            if not options.jobs_only:
                for delay, drop in [(0, False), (options.delay, False), (options.delay, True)]:
                    for size in (0, *BLOCKS):
                        await transfer(post, document, size, delay, drop)
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--delay", type=int, default=45, help="Extra latency per request, milliseconds")
    parser.add_argument("--jobs-only", action="store_true")
    parser.add_argument("--contention", action="store_true", help="Hold the temporary device DB for 250 ms")
    with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ):
        asyncio.run(run(Path(tmp), parser.parse_args()))
