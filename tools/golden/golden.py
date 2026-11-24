"""Golden replays: the proof that a refactor step changed nothing (docs/v3.5-refactor-plan.md section 2).

Replays the planner (replay model v3plan12, one worker, so every run is deterministic) on the trace folders listed in
traces.txt, one process per seed in parallel, and keeps each seed's stdout, stderr and decision dump (REPLAY_DECISIONS:
every CAT ship-snapshot's published plan and its plan sim's hull/armor/flux at the horizon). Two recordings compare
equal when every file matches line for line, ignoring timing lines.

  python tools/golden/golden.py record LABEL [--jobs N] [--no-build]   build tools/replay from the source, then record
  python tools/golden/golden.py build                                   build only (then record --no-build: the source
                                                                        is free to change while it records)
  python tools/golden/golden.py compare LABEL_A LABEL_B                 0 differing lines -> exit 0, else exit 1
  python tools/golden/golden.py list                                    the recordings kept

Recordings live outside the repo, in <smoke work_root>/combataitweaks/goldens/LABEL/ (each with a manifest of the git
commit and whether the tree was dirty). Take a new baseline after every deliberate behaviour change.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, os.path.dirname(HERE))
import tune_queue as tq  # noqa: E402

# GOLDEN_MODEL: another replay model, e.g. "vanilla" for a vanilla-vs-vanilla capture (no CAT ships: v3plan12 skips those)
MODEL = os.environ.get("GOLDEN_MODEL") or "v3plan12"
BUILD = os.path.join(os.environ.get("TEMP", PROJECT), "cat-golden-build")


def work():
    root = tq.smoke_config().get("work_root")
    if not root:
        sys.exit("no work_root in the smoke config (%LOCALAPPDATA%/starsector-smoke/config)")
    return os.path.join(root, "combataitweaks")


def golden_root():
    return os.path.join(work(), "goldens")


def trace_folders():
    """(name, folder) per seed: traces.txt lists run folders under work/tune-runs; every seed*-cat-* (or seed*-vanilla-*: a vanilla-vs-vanilla capture) inside is one."""
    runs = os.path.join(work(), "tune-runs")
    out = []
    # GOLDEN_TRACES: another list file (same format) to replay instead, e.g. an A/B arm's runs
    for line in open(os.environ.get("GOLDEN_TRACES") or os.path.join(HERE, "traces.txt"), encoding="utf-8"):
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        run_dir = os.path.join(runs, line, "traces")
        if not os.path.isdir(run_dir):
            sys.exit(f"missing run folder {run_dir}")
        tag = re.search(r"-(n\d+\w*)-", line + "-")
        tag = tag.group(1) if tag else line
        for seed in sorted(os.listdir(run_dir)):
            m = re.match(r"seed(\d+)-(?:cat|vanilla)-", seed)
            if m:
                out.append((f"{tag}_s{m.group(1)}", os.path.join(run_dir, seed)))
    return out


def git(*a):
    return subprocess.run(["git", *a], cwd=PROJECT, capture_output=True, text=True).stdout.strip()


def build():
    r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                        os.path.join(PROJECT, "tools", "replay.ps1"), "-BuildOnly", "-OutDir", BUILD])
    if r.returncode != 0:
        sys.exit("replay build failed")
    # the source the build came from: a recording's manifest reads this, not the tree at its end, so the next change
    # can be written while a recording runs (--no-build)
    json.dump({"commit": git("rev-parse", "HEAD"), "dirty": bool(git("status", "--porcelain", "--untracked-files=no"))},
              open(os.path.join(BUILD, "stamp.json"), "w"))


def record(a):
    if not a.no_build:
        build()
    java = open(os.path.join(BUILD, "java.txt")).read().strip()
    stdlib = open(os.path.join(BUILD, "stdlib.txt")).read().strip()
    out = os.path.join(golden_root(), a.label)
    if os.path.exists(out) and os.listdir(out):
        sys.exit(f"{out} exists; pick another label")
    os.makedirs(out, exist_ok=True)
    seeds = trace_folders()
    env = dict(os.environ, REPLAY_MODELS=MODEL, REPLAY_WORKERS="1")
    pending, running, t0 = list(seeds), [], time.time()
    while pending or running:
        while pending and len(running) < a.jobs:
            name, folder = pending.pop(0)
            base = os.path.join(out, name)
            e = dict(env, REPLAY_DECISIONS=base + ".dec")
            so, se = open(base + ".txt", "w"), open(base + ".err", "w")
            p = subprocess.Popen([java, "-Xmx3g", "-cp", os.path.join(BUILD, "classes") + ";" + stdlib,
                                  "org.starficz.combataitweaks.replay.ReplayKt", folder], stdout=so, stderr=se, env=e)
            running.append((name, p, so, se))
        time.sleep(2)
        for item in list(running):
            name, p, so, se = item
            if p.poll() is not None:
                so.close(); se.close(); running.remove(item)
                print(f"[{time.time() - t0:5.0f} s] {name} exit {p.returncode}", flush=True)
                if p.returncode != 0:
                    print(f"  FAILED: see {os.path.join(out, name)}.err", flush=True)
    stamp_path = os.path.join(BUILD, "stamp.json")
    stamp = json.load(open(stamp_path)) if os.path.exists(stamp_path) else {"commit": "?", "dirty": True}
    manifest = {"label": a.label, "model": MODEL, "commit": stamp["commit"], "dirty": stamp["dirty"],
                "seeds": [n for n, _ in seeds], "folders": dict(seeds), "time": time.strftime("%Y-%m-%d %H:%M:%S")}
    json.dump(manifest, open(os.path.join(out, "manifest.json"), "w"), indent=1)
    print(f"recorded {len(seeds)} seeds in {out} ({time.time() - t0:.0f} s)")


TIMING = re.compile(r"(\d+(\.\d+)?) ms|wall [0-9.]+|cpu [0-9.]+ s")


def norm(path):
    """A recording's file as compared: timing lines dropped, wall/cpu numbers blanked."""
    lines = []
    try:
        for line in open(path, encoding="utf-8", errors="replace"):
            if "[jfr,startup]" in line or line.startswith("timing "):
                continue
            lines.append(TIMING.sub("X", line.rstrip("\n")))
    except FileNotFoundError:
        lines.append("<missing>")
    return lines


def compare(a):
    da, db = (os.path.join(golden_root(), x) for x in (a.a, a.b))
    names = sorted({f for d in (da, db) for f in os.listdir(d) if f.endswith((".txt", ".err", ".dec"))})
    total = 0
    for f in names:
        x, y = norm(os.path.join(da, f)), norm(os.path.join(db, f))
        diffs = [(i, p, q) for i, (p, q) in enumerate(zip(x, y)) if p != q]
        n = len(diffs) + abs(len(x) - len(y))
        total += n
        if n:
            print(f"{f}: {n} differing lines ({len(x)} vs {len(y)})")
            for i, p, q in diffs[:a.show]:
                print(f"  {i}: - {p[:200]}\n  {i}: + {q[:200]}")
    print(f"{len(names)} files, {total} differing lines: " + ("IDENTICAL" if total == 0 else "DIFFERENT"))
    return 0 if total == 0 else 1


def list_(a):
    root = golden_root()
    for d in sorted(os.listdir(root)) if os.path.isdir(root) else []:
        m = os.path.join(root, d, "manifest.json")
        info = json.load(open(m)) if os.path.exists(m) else {}
        print(f"{d:30} {info.get('time', '?'):20} {info.get('commit', '?')[:8]}{' dirty' if info.get('dirty') else ''}"
              f"  {len(info.get('seeds', []))} seeds")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("record"); r.add_argument("label"); r.add_argument("--jobs", type=int, default=12)
    r.add_argument("--no-build", action="store_true")
    c = sub.add_parser("compare"); c.add_argument("a"); c.add_argument("b"); c.add_argument("--show", type=int, default=8)
    sub.add_parser("list")
    sub.add_parser("build")
    a = ap.parse_args()
    sys.exit({"record": record, "compare": compare, "list": list_, "build": lambda _: build()}[a.cmd](a) or 0)


if __name__ == "__main__":
    main()
