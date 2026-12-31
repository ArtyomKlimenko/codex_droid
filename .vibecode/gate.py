"""Portable project checks. Trusted commands run with the local user's permissions."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile

BUDGET = 480
ROOT = Path(__file__).resolve().parent.parent
POLICY = Path(__file__).with_name("checks.json")


def validate(policy):
    if not isinstance(policy, dict) or set(policy) != {"checks"}:
        raise ValueError("expected an object containing checks")
    checks = policy["checks"]
    if not isinstance(checks, list) or not checks:
        raise ValueError("at least one required check is needed")
    names = set()
    budget = 0
    for item in checks:
        if not isinstance(item, dict) or set(item) - {"name", "argv", "timeout", "evidence", "minimum"}:
            raise ValueError("unknown check field")
        name, argv = item.get("name"), item.get("argv")
        if not isinstance(name, str) or not re.fullmatch(r"[a-zA-Z0-9._-]{1,60}", name) or name in names:
            raise ValueError("each check needs a unique short name")
        names.add(name)
        if not isinstance(argv, list) or not argv or not all(
                isinstance(arg, str) and arg and "\0" not in arg for arg in argv):
            raise ValueError(f"{name} needs an argv array")
        timeout = item.get("timeout", 60)
        if type(timeout) is not int or timeout < 1:
            raise ValueError(f"{name} has an invalid timeout")
        budget += timeout
        if item.get("evidence") not in ("exit", "unittest", "pytest"):
            raise ValueError(f"{name} needs evidence exit, unittest or pytest")
        minimum = item.get("minimum", 1)
        if type(minimum) is not int or minimum < 1 or (
                item["evidence"] == "exit" and "minimum" in item):
            raise ValueError(f"{name} has an invalid minimum")
    if budget > BUDGET:
        raise ValueError(f"combined timeouts exceed {BUDGET}s")
    return checks


def evidence(item, output):
    kind = item["evidence"]
    if kind == "exit":
        return True
    minimum = item.get("minimum", 1)
    output = re.sub(r"\x1b\[[0-9;]*m", "", output).strip()
    if kind == "unittest":
        match = re.search(r"(?m)^Ran (\d+) tests? in [^\n]+\s+OK\Z", output)
        return bool(match and int(match[1]) >= minimum)
    last = output.splitlines()[-1].strip(" =") if output else ""
    match = re.fullmatch(r"(\d+) passed(?:, \d+ warnings?)? in [0-9.]+s(?: \([0-9:]+\))?", last)
    return bool(match and int(match[1]) >= minimum)


def run_check(item, root, verbose):
    # Bound captured memory. A test failure cannot inject its output into a Stop continuation.
    # A same-size edit in the same second can match stale timestamp-based .pyc files.
    # A new prefix avoids reading existing bytecode. -B alone only suppresses writes.
    with tempfile.TemporaryFile() as log, tempfile.TemporaryDirectory(prefix="vibe-pyc-") as cache:
        env = dict(os.environ, PYTHONPYCACHEPREFIX=cache, PYTHONDONTWRITEBYTECODE="1")
        proc = subprocess.Popen(item["argv"], cwd=root, stdin=subprocess.DEVNULL,
                                env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            code = proc.wait(timeout=item.get("timeout", 60))
        except subprocess.TimeoutExpired:
            if os.name == "posix":
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            else:
                proc.kill()
            proc.wait()
            raise
        log.seek(max(0, log.tell() - 65536))
        output = log.read().decode("utf-8", "replace")
    if verbose:
        print(output, end="")
    return code == 0 and evidence(item, output)


def verify(policy, root, verbose=False):
    for item in validate(policy):
        if verbose:
            print("Checking", item["name"], flush=True)
        if not run_check(item, root, verbose):
            raise ValueError(f"{item['name']} failed or lacks completion evidence")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hook", metavar="POLICY_SHA256")
    args = parser.parse_args()
    try:
        if args.hook:
            event = json.load(sys.stdin)
            if not isinstance(event, dict) or event.get("hook_event_name") != "Stop":
                raise ValueError("expected Stop")
        data = POLICY.read_bytes()
        if args.hook and hashlib.sha256(data).hexdigest() != args.hook:
            raise ValueError("policy changed")
        verify(json.loads(data), ROOT, verbose=not args.hook)
        if data != POLICY.read_bytes():
            raise ValueError("policy changed during checks")
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        if not args.hook:
            print(f"FAIL {error}", file=sys.stderr)
            return 1
        # A previous block never exempts the next attempt.
        print(json.dumps({"decision": "block", "reason": (
            "Required checks did not pass. Inspect .vibecode/checks.json and the installed "
            "gate before running python3 -IB .vibecode/gate.py. Respect scope, preserve "
            "tests and report external blockers. A changed policy requires review."
        )}))
        return 0
    print("{}" if args.hook else "PASS required checks")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
