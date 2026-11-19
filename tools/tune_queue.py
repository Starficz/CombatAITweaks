"""Feeds CAT tuning rounds to running tuning servers (the check mod's "tuneserver" groups), one round per job.

Start the servers once (they stay in their battle until told to stop), from the mods folder:
    CAT_TRACE=false bash <native-smoke>/scripts/smoke.sh checks CombatAITweaks \
        tuneserver,tuneserver2,tuneserver3,tuneserver4,tuneserver5,tuneserver6 --shards 6 --limit 86400

Then, as often as needed:
    python tools/tune_queue.py run --seeds 1-24 --modes cat,vanilla --label baseline
    python tools/tune_queue.py run --seeds 1-24 --modes cat --set "horizon=8" --set "horizon=12" --label horizon
    python tools/tune_queue.py status
    python tools/tune_queue.py stop          # each server ends its run (verdict COMPLETE) after its current round

A run hands each idle server its next round, but never starts two rounds within --gap seconds of each other, and
only while the machine's CPU use was under --cpu % over the last second (battle starts are the heavy part; spreading
them keeps every game at full pace), collects each round's result file and writes
them to OUT/results.txt, the format tools/tune_report.py reads (one "TUNE settings" line before each round's line).

Servers are found in the smoke runner's work folder (work_root in %LOCALAPPDATA%/starsector-smoke/config): every
work_root/OWNER/slotN/run whose game is alive and has written saves/common/cat_tune_ready.data. Each server's mailbox is
its own saves/common: the job file cat_tune_job.data (written whole by renaming, taken and deleted by the game) and
the result files cat_tune_result_<id>.data.
"""
import argparse
import ctypes
import os
import sys
import time
from datetime import datetime

JOB, READY, RESULT = "cat_tune_job.data", "cat_tune_ready.data", "cat_tune_result_"


def log(msg):
    print(f"[{datetime.now():%H:%M:%S}] {msg}", flush=True)


def smoke_config():
    root = os.path.join(os.environ.get("LOCALAPPDATA", ""), "starsector-smoke", "config")
    cfg = {}
    try:
        with open(root, encoding="utf-8") as f:
            for line in f:
                if "=" in line:
                    k, v = line.rstrip("\n").split("=", 1)
                    cfg[k.strip()] = v.strip()
    except OSError:
        pass
    return cfg


def pid_alive(pid):
    """Whether a Windows process is still running (OpenProcess + GetExitCodeProcess; 259 = STILL_ACTIVE)."""
    k = ctypes.windll.kernel32
    h = k.OpenProcess(0x1000, False, pid)  # PROCESS_QUERY_LIMITED_INFORMATION
    if not h:
        return False
    try:
        code = ctypes.c_ulong()
        return bool(k.GetExitCodeProcess(h, ctypes.byref(code))) and code.value == 259
    finally:
        k.CloseHandle(h)


class Server:
    def __init__(self, slot_dir):
        self.slot = os.path.basename(slot_dir)
        self.run = os.path.join(slot_dir, "run")
        self.common = os.path.join(self.run, "saves", "common")
        self.job = None          # (job id, round) handed to it and not finished
        self.since = 0.0         # when that job was handed over
        self.dead = False

    def alive(self):
        try:
            pid_file = os.path.join(self.run, "game.pid")
            pid = int(open(pid_file).read().strip())
            ready = os.path.join(self.common, READY)
            # a ready file from an earlier game in this folder doesn't count
            return os.path.exists(ready) and os.path.getmtime(ready) >= os.path.getmtime(pid_file) and pid_alive(pid)
        except (OSError, ValueError):
            return False

    def job_waiting(self):
        return os.path.exists(os.path.join(self.common, JOB))

    def send(self, text):
        tmp = os.path.join(self.common, JOB + ".tmp")
        with open(tmp, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        os.replace(tmp, os.path.join(self.common, JOB))  # whole or not at all: the game never reads half a job

    def copy_trace(self, since, dest):
        """The battle trace folder this server started after [since] (one traced round at a time), copied to dest."""
        import shutil
        root = os.path.join(self.common, "cat_trace")
        if not os.path.isdir(root):
            return None
        new = [os.path.join(root, d) for d in os.listdir(root) if os.path.getmtime(os.path.join(root, d)) >= since - 1]
        if not new:
            return None
        src = max(new, key=os.path.getmtime)
        # file by file, skipping the game's half-written ".inprogress" parts (it renames them when done, so one can
        # vanish mid-copy) and anything else that disappears; trace_report.py reads part_*.data as they are
        os.makedirs(dest, exist_ok=True)
        for name in os.listdir(src):
            if name.endswith(".inprogress"):
                continue
            try:
                shutil.copy2(os.path.join(src, name), os.path.join(dest, name))
            except OSError:
                pass
        return dest

    def take_flights(self, job_id, dest):
        """The flight recorder's dumps for this round (saves/common/cat_flight/<job id>_*), moved to dest."""
        import shutil
        root = os.path.join(self.common, "cat_flight")
        if not os.path.isdir(root):
            return 0
        n = 0
        for name in os.listdir(root):
            if name.startswith(job_id + "_") and not name.endswith(".inprogress"):
                os.makedirs(dest, exist_ok=True)
                try:
                    shutil.move(os.path.join(root, name), os.path.join(dest, name))
                    n += 1
                except OSError:
                    pass
        return n

    def take_result(self, job_id):
        path = os.path.join(self.common, RESULT + job_id + ".data")
        if not os.path.exists(path):
            return None
        with open(path, encoding="utf-8", errors="replace") as f:
            text = f.read()
        os.remove(path)
        return text


class Cpu:
    """Whole-machine CPU use over the last second (Windows GetSystemTimes), for the --cpu gate."""

    def __init__(self):
        self.last = self._times()
        self.at = time.time()
        self.busy = 0.0

    @staticmethod
    def _times():
        import ctypes
        from ctypes import wintypes
        idle, kernel, user = wintypes.FILETIME(), wintypes.FILETIME(), wintypes.FILETIME()
        ctypes.windll.kernel32.GetSystemTimes(ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user))
        v = lambda f: (f.dwHighDateTime << 32) | f.dwLowDateTime
        return v(idle), v(kernel), v(user)

    def update(self):
        """Refreshes the reading once a second; returns the busy share (0..1) of the last full second."""
        now = time.time()
        if now - self.at >= 1.0:
            cur = self._times()
            idle = cur[0] - self.last[0]
            total = (cur[1] - self.last[1]) + (cur[2] - self.last[2])  # kernel time includes idle
            self.busy = 1.0 - idle / total if total > 0 else 0.0
            self.last, self.at = cur, now
        return self.busy


def find_servers(owner):
    work = smoke_config().get("work_root")
    if not work:
        sys.exit("No work_root in the smoke config: run smoke.sh setup first")
    base = os.path.join(work, owner)
    if not os.path.isdir(base):
        return []
    slots = sorted((d for d in os.listdir(base) if d.startswith("slot")), key=lambda d: int(d[4:] or 0))
    return [s for s in (Server(os.path.join(base, d)) for d in slots) if s.alive()]


def parse_seeds(text):
    seeds = []
    for part in text.split(","):
        part = part.strip()
        if "-" in part:
            a, b = part.split("-", 1)
            seeds += range(int(a), int(b) + 1)
        elif part:
            seeds.append(int(part))
    return seeds


def cmd_run(a):
    servers = find_servers(a.owner)
    waited = 0
    while len(servers) < a.min_servers and waited < a.wait:
        if waited == 0:
            log(f"{len(servers)} server(s) ready, waiting for {a.min_servers} (up to {a.wait} s)")
        time.sleep(10)
        waited += 10
        servers = find_servers(a.owner)
    if not servers:
        sys.exit("No tuning server running: start the tuneserver groups first (see this file's header)")
    log(f"servers: {', '.join(s.slot for s in servers)}")

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    out = a.out or os.path.join(smoke_config()["work_root"], a.owner, "tune-runs", f"{stamp}-{a.label}")
    os.makedirs(out, exist_ok=True)
    results = os.path.join(out, "results.txt")

    settings_list = a.set or [""]
    modes = [m.strip() for m in a.modes.split(",") if m.strip()]
    queue = []
    n = 0
    # vanilla and clone rounds don't read the settings: once per seed, not once per setting. Seed by seed, so a run
    # stopped early still has every setting on the seeds it got through
    for seed in parse_seeds(a.seeds):
        for mode in modes:
            for settings in (settings_list if mode == "cat" else [""]):
                n += 1
                queue.append(dict(id=f"{stamp}-{n}", seed=seed, mode=mode, settings=settings))
    total = len(queue)
    log(f"{total} rounds to {out}")
    with open(os.path.join(out, "run.txt"), "w", encoding="utf-8") as f:
        f.write(" ".join(sys.argv) + "\n")

    done, last_start, last_scan = 0, 0.0, time.time()
    cpu = Cpu() if a.cpu < 100 else None
    timeout = max(900.0, a.seconds * 4)  # real seconds before a round counts as lost (a round runs ~3x real time)
    while done < total:
        now = time.time()
        # servers started after the run began (or restarted in a lost one's slot) join it
        if now - last_scan > 30:
            last_scan = now
            known = {s.slot: s for s in servers}
            for ns in find_servers(a.owner):
                old = known.get(ns.slot)
                if old is None:
                    servers.append(ns)
                    log(f"{ns.slot} joined")
                elif old.dead and not old.job and ns.alive():
                    old.dead = False
                    log(f"{ns.slot} is back")
        for s in servers:
            if s.dead:
                continue
            if s.job:
                text = s.take_result(s.job["id"])
                if text is not None:
                    with open(results, "a", encoding="utf-8") as f:
                        f.write(text)
                    done += 1
                    line = next((l for l in text.splitlines() if " TUNE seed=" in l), "")
                    brief = " ".join(w for w in line.split() if w.split("=")[0] in ("time", "winner", "hull", "batches"))
                    log(f"{done}/{total} {s.slot}: seed {s.job['seed']} {s.job['mode']} done ({brief})")
                    if a.trace:
                        dest = s.copy_trace(s.since, os.path.join(
                            out, "traces", f"seed{s.job['seed']}-{s.job['mode']}-{s.job['id']}"))
                        if dest:
                            log(f"   trace: {dest}")
                    s.take_flights(s.job["id"], os.path.join(out, "flights"))
                    s.job = None
                elif not s.alive() or now - s.since > timeout:
                    log(f"{s.slot} lost its round (seed {s.job['seed']} {s.job['mode']}): "
                        + ("game ended" if not s.alive() else f"no result after {timeout:.0f} s") + "; queued again")
                    queue.insert(0, s.job)
                    s.job = None
                    s.dead = True
                    continue
            if s.job or not queue or s.job_waiting() or now - last_start < a.gap or not s.alive():
                continue
            # a battle start is the heavy part: only with headroom (CPU under --cpu % over the last second)
            if cpu is not None and cpu.update() * 100 >= a.cpu:
                continue
            j = queue.pop(0)
            s.send(f"id={j['id']}\nseed={j['seed']}\nmode={j['mode']}\nsettings={j['settings']}\n"
                   f"fp={a.fp:g}\nseconds={a.seconds:g}\ntrace={1 if a.trace else 0}\n")
            s.job, s.since, last_start = j, now, now
            log(f"{s.slot}: seed {j['seed']} {j['mode']}" + (f" [{j['settings']}]" if j["settings"] else ""))
        if all(s.dead for s in servers):
            sys.exit(f"Every server is gone; {done}/{total} rounds in {results}")
        time.sleep(1)
    log(f"done: {total} rounds in {results}")
    print(f"RESULTS: {out}")


def cmd_status(a):
    servers = find_servers(a.owner)
    if not servers:
        print("no tuning server running")
    for s in servers:
        print(f"{s.slot}: running, job file {'waiting' if s.job_waiting() else 'none'}")


def cmd_stop(a):
    servers = find_servers(a.owner)
    for s in servers:
        while s.job_waiting():  # let it take its queued round first
            time.sleep(2)
        s.send("stop\n")
        log(f"{s.slot}: stop sent (it ends after its current round)")
    if not servers:
        print("no tuning server running")


def main():
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("--owner", default="combataitweaks", help="the smoke owner (project.sh OWNER)")
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="queue rounds and collect their results")
    r.add_argument("--seeds", required=True, help="e.g. 1-24 or 1,2,5-8")
    r.add_argument("--modes", default="cat,vanilla", help="cat, vanilla, clone (vanilla AI on variants cloned as for "
                   "CAT: the harness's control), comma separated (vanilla and clone rounds don't depend on --set)")
    r.add_argument("--trace", action="store_true", help="record the battle trace in every round (costs CPU; vanilla "
                   "rounds get ships and hits only) and copy each to OUT/traces/seedN-MODE-ID for tools/trace_report.py")
    r.add_argument("--set", action="append", help="CAT settings for the cat rounds, space separated name=value; "
                   "repeat for several settings (each gets every seed)")
    r.add_argument("--fp", type=float, default=60, help="fleet points per side")
    r.add_argument("--seconds", type=float, default=240, help="game seconds cap per round")
    r.add_argument("--gap", type=float, default=5, help="real seconds between any two round starts (at least)")
    r.add_argument("--cpu", type=float, default=85, help="start a round only while CPU use is under this %% (100: off)")
    r.add_argument("--label", default="tune", help="the run folder's name")
    r.add_argument("--out", help="the run folder (default work_root/OWNER/tune-runs/TIME-LABEL)")
    r.add_argument("--min-servers", type=int, default=1, help="servers to wait for before starting")
    r.add_argument("--wait", type=int, default=900, help="seconds to wait for them")
    r.set_defaults(fn=cmd_run)
    sub.add_parser("status", help="list running servers").set_defaults(fn=cmd_status)
    sub.add_parser("stop", help="end every server's run after its current round").set_defaults(fn=cmd_stop)
    a = p.parse_args()
    a.fn(a)


if __name__ == "__main__":
    main()
