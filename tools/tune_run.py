"""One command for a tuning run: clean stop, build check, launch with health checks, run, watchdog.

    python tools/tune_run.py run --seeds 2,6,8,1,4,5,12 --set "fleetPlan=2 horizon=20" --label n36-x [--trace]
    python tools/tune_run.py stop      # cancel queues, stop launchers, end every slot game, verify none are left
    python tools/tune_run.py status

Why (2026-11-17): stopping the launcher by hand mid-launch orphaned games at the main menu, which held their slots;
a slot that failed to start left the queue waiting for six servers forever. This wraps smoke.sh and tune_queue.py:
- stop: smoke.sh stop, kill the launchers this tool started, then end every game whose command line names a slot,
  and check that none are left;
- run: stop, build the jar (refuses to launch on a failed build), launch N servers, wait for them (a slot with no
  ready file after --boot seconds gets one replacement server launched on its own, up to --retries), start the queue
  on the servers that are ready (at least --min), then watch: a server that is gone or whose log hasn't moved for
  --stall seconds is ended and replaced; tune_queue re-queues its round and takes the new server when it's ready.
- staging (2026-11-17: slot5 had a real `data` folder where the staging junction goes, so every launch there failed
  with "mklink failed", and the spares took the same slot): stop removes such stale folders from every slot's staged
  mod, and a slot whose stage.log shows a failure is cleaned and replaced at once (not after --boot), without using
  up a retry.
"""
import argparse
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
PROJECT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
import tune_queue as tq  # noqa: E402

OWNER = "combataitweaks"
SMOKE = os.path.join(os.path.expanduser("~"), ".claude", "skills", "starsector-native-smoke", "scripts", "smoke.sh")
GROUPS = ["tuneserver", "tuneserver2", "tuneserver3", "tuneserver4", "tuneserver5", "tuneserver6"]


def log(msg):
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


def work_dir():
    return os.path.join(tq.smoke_config()["work_root"], OWNER)


def state_file():
    return os.path.join(work_dir(), "tune_run_state.json")


def load_state():
    try:
        with open(state_file(), encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {"launchers": []}


def save_state(st):
    with open(state_file(), "w", encoding="utf-8") as f:
        json.dump(st, f)


def ps(cmd):
    return subprocess.run(["powershell", "-NoProfile", "-Command", cmd], capture_output=True, text=True).stdout


def slot_games():
    """(pid, slot) of every running game JVM whose command line names a smoke slot."""
    out = ps("Get-CimInstance Win32_Process -Filter \"Name like 'java%'\" | Where-Object { $_.CommandLine -match 'slot(\\d)' }"
             " | ForEach-Object { \"$($_.ProcessId) $($matches[1])\" }")
    games = []
    for line in out.splitlines():
        parts = line.split()
        if len(parts) == 2 and parts[0].isdigit():
            games.append((int(parts[0]), int(parts[1])))
    return games


REPARSE = getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)


def is_link(path):
    """A symlink or a junction (os.path.islink misses junctions before Python 3.12)."""
    try:
        return bool(os.stat(path, follow_symlinks=False).st_file_attributes & REPARSE) or os.path.islink(path)
    except OSError:
        return False


def has_links(path):
    for root, dirs, files in os.walk(path, followlinks=False):
        for n in dirs + files:
            if is_link(os.path.join(root, n)):
                return True
    return False


def slot_dirs():
    w = work_dir()
    try:
        return sorted(n for n in os.listdir(w) if re.fullmatch(r"slot\d+", n))
    except OSError:
        return []


def clean_staged(slots=None):
    """Remove real folders in a slot's staged mod where staging puts a junction to the project (data, test, tools...):
    a half-finished staging leaves them, and every later staging in that slot then fails on mklink. Only folders named
    like one of the project's own top-level folders, never `jars` (staging fills it), never anything holding a link."""
    name = os.path.basename(PROJECT)
    linked = {n for n in os.listdir(PROJECT) if os.path.isdir(os.path.join(PROJECT, n))} - {"jars"}
    removed = 0
    for slot in slots or slot_dirs():
        staged = os.path.join(work_dir(), slot, "run", "staged", name)
        if not os.path.isdir(staged) or is_link(staged):
            continue
        for n in os.listdir(staged):
            d = os.path.join(staged, n)
            if n not in linked or is_link(d) or not os.path.isdir(d):
                continue
            if has_links(d):
                log(f"{slot}: stale staged folder {n} holds links, left alone: {d}")
                continue
            shutil.rmtree(d)
            removed += 1
            log(f"{slot}: removed stale staged folder {n} (a real folder where staging links the project)")
    return removed


FAILED = re.compile(r"failed|error:", re.I)


def stage_failures(since, seen):
    """Slots whose stage.log, written since [since], shows a failed staging (and no "Staged ... in" line). [seen] holds
    (slot, mtime) already handled."""
    out = []
    for slot in slot_dirs():
        f = os.path.join(work_dir(), slot, "run", "stage.log")
        try:
            mt = os.path.getmtime(f)
            if mt < since or (slot, mt) in seen:
                continue
            text = open(f, encoding="utf-8", errors="replace").read()
        except OSError:
            continue
        if FAILED.search(text) and not re.search(r"^Staged ", text, re.M):
            seen.add((slot, mt))
            out.append(slot)
    return out


def kill_tree(pid):
    subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)


def bash(*args, env=None, background=False, logfile=None):
    cmd = ["bash", SMOKE] + list(args)
    e = dict(os.environ, **(env or {}))
    if background:
        f = open(logfile, "a", encoding="utf-8") if logfile else subprocess.DEVNULL
        p = subprocess.Popen(cmd, cwd=os.path.dirname(PROJECT), env=e, stdout=f, stderr=subprocess.STDOUT,
                             creationflags=0x00000200)  # CREATE_NEW_PROCESS_GROUP
        return p.pid
    return subprocess.run(cmd, cwd=os.path.dirname(PROJECT), env=e, capture_output=True, text=True)


def cmd_stop(_=None):
    r = bash("stop", OWNER)
    log((r.stdout or r.stderr).strip().splitlines()[-1] if (r.stdout or r.stderr).strip() else "smoke stop")
    st = load_state()
    for pid in st.get("launchers", []):
        kill_tree(pid)
    st["launchers"] = []
    save_state(st)
    for pid, slot in slot_games():
        kill_tree(pid)
        log(f"ended slot{slot} game {pid}")
    time.sleep(2)
    left = slot_games()
    if left:
        sys.exit(f"games still running: {left}")
    log("stopped: no slot games left")
    clean_staged()


def build():
    log("building the mod jar")
    jar = os.path.join(os.environ.get("TEMP", "."), "tune_run_check.jar")
    r = subprocess.run(["powershell", "-NoProfile", "-File", os.path.join(PROJECT, "native-smoke", "live", "build-jar.ps1"),
                        "-OutJar", jar], capture_output=True, text=True)
    if r.returncode != 0 or "built" not in r.stdout:
        print(r.stdout[-3000:], r.stderr[-2000:])
        sys.exit("build failed: not launching")


def launch(groups, logname):
    lf = os.path.join(work_dir(), logname)
    args = ["checks", PROJECT.replace("\\", "/"), ",".join(groups), "--limit", "86400"]
    if len(groups) > 1:
        args[3:3] = ["--shards", str(len(groups))]
    pid = bash(*args, env={"CAT_TRACE": "false"}, background=True, logfile=lf)
    st = load_state()
    st.setdefault("launchers", []).append(pid)
    save_state(st)
    log(f"launched {', '.join(groups)} (launcher {pid}, log {lf})")


def ready_servers():
    return [s for s in tq.find_servers(OWNER) if s.alive()]


def log_age(slot):
    """Seconds since the slot's game log last changed, or None without one."""
    f = os.path.join(work_dir(), slot, "run", "launch.log")
    try:
        return time.time() - os.path.getmtime(f)
    except OSError:
        return None


SPARES = {"n": 0}


def launch_spare(why):
    SPARES["n"] += 1
    log(f"{why}: launching a replacement")
    launch([f"tuneserver{7 + SPARES['n'] % 2}"], f"tune_run_spare{SPARES['n']}.log")


def replace_stage_failures(since, seen, budget):
    """Failed stagings since [since]: the slot is cleaned and a replacement launched at once, up to budget["left"]."""
    for slot in stage_failures(since, seen):
        clean_staged([slot])
        if budget["left"] <= 0:
            log(f"{slot}: staging failed; no replacements left")
            continue
        budget["left"] -= 1
        launch_spare(f"{slot}: staging failed (see {slot}/run/stage.log), cleaned")


def wait_ready(want, boot, retries, since, seen, budget):
    t0 = time.time()
    tries = 0
    while True:
        n = len(ready_servers())
        if n >= want:
            return n
        replace_stage_failures(since, seen, budget)
        if time.time() - t0 > boot:
            if tries >= retries:
                return n
            tries += 1
            missing = want - n
            log(f"{n}/{want} servers ready after {boot} s: launching {missing} replacement(s) (try {tries}/{retries})")
            for k in range(missing):
                launch_spare("not ready")
            t0 = time.time()
        time.sleep(10)


def cmd_run(a):
    cmd_stop()
    build()
    since = time.time() - 1
    seen = set()
    budget = {"left": a.retries * a.servers}
    launch(GROUPS[:a.servers], "tune_run_launch.log")
    n = wait_ready(a.servers, a.boot, a.retries, since, seen, budget)
    log(f"{n} server(s) ready: {', '.join(s.slot for s in ready_servers())}")
    if n < a.min:
        cmd_stop()
        sys.exit(f"only {n} servers came up (need {a.min})")
    qlog = os.path.join(work_dir(), f"tune_run_{a.label}.log")
    q = ["python", os.path.join(HERE, "tune_queue.py"), "run", "--seeds", a.seeds, "--modes", a.modes,
         "--seconds", str(a.seconds), "--label", a.label, "--min-servers", str(n), "--wait", "60",
         "--gap", "5", "--cpu", "85"]
    for s in a.set or []:
        q += ["--set", s]
    if a.trace:
        q.append("--trace")
    log(f"queue: {' '.join(q[2:])}  (log {qlog})")
    with open(qlog, "w", encoding="utf-8") as f:
        proc = subprocess.Popen(q, cwd=PROJECT, stdout=f, stderr=subprocess.STDOUT)
    replaced = 0
    seen_lines = 0
    while proc.poll() is None:
        time.sleep(30)
        try:
            lines = open(qlog, encoding="utf-8").read().splitlines()
        except OSError:
            lines = []
        for line in lines[seen_lines:]:
            if " done (" in line or "lost its round" in line or "joined" in line:
                print(line, flush=True)
        seen_lines = len(lines)
        replace_stage_failures(since, seen, budget)
        # the watchdog: a game that is gone or whose log has stalled is ended and replaced
        live = {slot for _, slot in slot_games()}
        for s in tq.find_servers(OWNER):
            n_slot = int(s.slot.replace("slot", "")) if s.slot.replace("slot", "").isdigit() else None
            age = log_age(s.slot)
            gone = n_slot is not None and n_slot not in live
            stalled = age is not None and age > a.stall
            if (gone or stalled) and replaced < a.retries * a.servers:
                for pid, slot in slot_games():
                    if slot == n_slot:
                        kill_tree(pid)
                replaced += 1
                launch_spare(f"{s.slot} {'is gone' if gone else f'stalled {age:.0f} s'}: ended")
    tail = open(qlog, encoding="utf-8").read().splitlines()[-3:]
    for line in tail:
        print(line, flush=True)
    if a.stop_after:
        cmd_stop()


def cmd_status(_):
    games = slot_games()
    print(f"slot games: {', '.join(f'slot{s} ({p})' for p, s in sorted(games, key=lambda g: g[1])) or 'none'}")
    for s in tq.find_servers(OWNER):
        age = log_age(s.slot)
        print(f"{s.slot}: ready={s.alive()} job={'waiting' if s.job_waiting() else 'none'}"
              + (f" log {age:.0f} s old" if age is not None else ""))


def main():
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--seeds", required=True)
    r.add_argument("--set", action="append", help="settings, space separated name=value in ONE argument")
    r.add_argument("--label", required=True)
    r.add_argument("--modes", default="cat")
    r.add_argument("--seconds", type=float, default=600)
    r.add_argument("--trace", action="store_true")
    r.add_argument("--servers", type=int, default=6)
    r.add_argument("--min", type=int, default=4, help="fewest ready servers to start with")
    r.add_argument("--boot", type=int, default=600, help="seconds for servers to come up before replacing")
    r.add_argument("--retries", type=int, default=2)
    r.add_argument("--stall", type=int, default=600, help="seconds without game log output before a server is replaced")
    r.add_argument("--stop-after", action="store_true", help="stop the servers when the run is done")
    r.set_defaults(func=cmd_run)
    sub.add_parser("stop").set_defaults(func=cmd_stop)
    sub.add_parser("status").set_defaults(func=cmd_status)
    a = p.parse_args()
    a.func(a)


main()
