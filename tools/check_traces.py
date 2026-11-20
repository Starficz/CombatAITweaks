"""Sanity checks over traced runs: the bugs found by hand on 2026-11-20, as standing checks.

    python tools/check_traces.py RUN [RUN ...] [--every N] [--replay GOLDEN_DIR] [--examples K]

RUN: a tune-runs folder name or path (its traces/seed*-cat-* are read). Every snapshot is read unless --every N.
--replay: a goldens/<label> folder of replay outputs on those traces, for the per-ship sim-vs-real outliers.

Checks, per seed (each flags counts and a few examples):
  capture  timing drift   a weapon's cooldown / burst delay / charge-up / turn rate / damage / flux cost / range
                          away from its own usual value (the refire-ratio bug: a needler at 1/91 of its cooldown;
                          the turn rate read mid-transient); ranges drifting under 12 % are ECM / CR, not flagged
           dps outliers   a weapon's sustained dps far above other weapons of the same signature
           own flux       a shooter whose own weapons put more flux in 1 s than a set share of its capacity (the
                          event margin then passes the cap: "unsaveable" at full hull)
           engines        ship limits pinned at 1 (flamed-out getters) or far above the ship's usual (post-burn boost)
           system timers  a system's cooldown / cycle away from its usual (the phase cloak's time mult)
           fighters       share of fighters that carry weapons (the HIDDEN-slot bug)
           lockouts       share of ship shooters with an attack-module lockout captured (0: reflection failed)
  planner  give-ups       CAT ships marked unsaveable while healthy (hull >= 80 %, flux <= 30 %)
           parked         CAT ships still (< 30 su/s) beyond their range for long stretches, by mode (A / R)
           retreat flips  retreat <-> advance switches per ship-second, and the median retreat length
  sim      outliers       (--replay) the ships whose forecast fire exceeds real the most, from 'fire by shooter'
"""
import argparse
import collections
import glob
import json
import math
import os
import re
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import tune_queue as tq  # noqa: E402


# top speed above usual by up to this is the zero-flux boost (50 base, Helmsmanship and hullmods add some)
ZERO_FLUX_BOOST_ROOM = 75


def runs_root():
    root = tq.smoke_config().get("work_root")
    return os.path.join(root, "combataitweaks", "tune-runs") if root else "."


def snapshots(seed_dir, every):
    groups = collections.defaultdict(list)
    for f in glob.glob(os.path.join(seed_dir, "snap_*_*.data")):
        m = re.search(r"snap_(\d+)_(\d+)\.data$", f)
        groups[int(m.group(1))].append((int(m.group(2)), f))
    for n, k in enumerate(sorted(groups)):
        if every > 1 and n % every:
            continue
        txt = "".join(open(f, encoding="utf-8").read() for _, f in sorted(groups[k]))
        try:
            yield json.loads(txt)
        except ValueError as e:
            print(f"    unreadable snapshot {k}: {e}")


def ship_records(seed_dir):
    for f in sorted(glob.glob(os.path.join(seed_dir, "part_*.data"))):
        for line in open(f, encoding="utf-8", errors="replace"):
            if line.startswith('{"k":"ship"'):
                try:
                    yield json.loads(line)
                except ValueError:
                    pass


class Flags:
    def __init__(self, k):
        self.k = k
        self.n = collections.Counter()
        self.ex = collections.defaultdict(list)

    def add(self, check, example):
        self.n[check] += 1
        if len(self.ex[check]) < self.k:
            self.ex[check].append(example)


def drift(values):
    """(usual, worst ratio away from it) over a series; usual is the mode of the rounded values."""
    vals = [v for v in values if v is not None]
    if len(vals) < 3:
        return None, 1.0
    usual = collections.Counter(round(v, 4) for v in vals).most_common(1)[0][0]
    if usual <= 0:
        return usual, 1.0
    worst = max(max(v / usual, usual / v) if v > 0 else float("inf") for v in vals)
    return usual, worst


def check_capture(seed_dir, every, fl, out):
    weap = collections.defaultdict(list)   # (ship, mount, mode, kind) -> [(t, w)]
    sysv = collections.defaultdict(list)   # (ship, field) -> [(t, v)]
    limits = collections.defaultdict(list) # ship -> [(t, ship rec)]
    fighters = armed = shooters = locked = 0
    ownflux = collections.Counter()
    for s in snapshots(seed_dir, every):
        t = s.get("time", 0.0)
        ships = {x["id"]: x for x in s.get("ships", [])}
        inp = s.get("inputs", {})
        defs = inp.get("defenses", {})
        shooter_ids = set()
        for sh in inp.get("shooters", []):
            sid = sh["shipId"]
            shooter_ids.add(sid)
            rec = ships.get(sid, {})
            if rec.get("hullClass") != "FIGHTER":
                shooters += 1
                locked += any(v > 0 for v in sh.get("attackLocks", []))
            for w in sh.get("weapons", []):
                key = (sid, round(w.get("mountX", 0)), round(w.get("mountY", 0)), w.get("mode"), w.get("kind"))
                weap[key].append((t, w))
            # own flux in 1 s at full fire: each flux weapon's cost per cycle over its cycle
            d = defs.get(sid)
            if d and d.get("maxFlux", 0) > 0 and rec.get("hullClass") != "FIGHTER":
                per_s = 0.0
                for w in sh.get("weapons", []):
                    if w.get("missile") is not None or w.get("fluxCost", 0) <= 0:
                        continue
                    if w.get("mode") == "BEAM":
                        per_s += w["fluxCost"]
                        continue
                    cycle = w.get("chargeUp", 0) + max(1, w.get("burstSize", 1)) * w.get("burstDelay", 0) + w.get("cooldown", 0)
                    per_s += w["fluxCost"] / max(cycle, 0.05)
                if per_s >= 0.8 * d["maxFlux"]:
                    ownflux[sid] += 1
                    fl.add("own flux >= 80% of cap in 1 s", f"{sid[:8]} {rec.get('hullId', '')} t={t:.0f} {per_s:.0f}/s vs cap {d['maxFlux']:.0f}")
            st = sh.get("systemThreat") or {}
            for f in ("cycle",):
                if st.get(f):
                    sysv[(sid, "threat." + f)].append((t, st[f]))
            ss = sh.get("system") or {}
            for f in ("cooldown", "onTime", "chargeUp"):
                if ss.get(f):
                    sysv[(sid, "shooterSystem." + f)].append((t, ss[f]))
        for sid, rec in ships.items():
            if rec.get("hullClass") == "FIGHTER":
                fighters += 1
                armed += sid in shooter_ids
            else:
                limits[sid].append((t, rec))
                sy = rec.get("system") or {}
                if sy.get("cooldownDur"):
                    sysv[(sid, "system.cooldownDur")].append((t, sy["cooldownDur"]))
    # weapon timing drift
    for key, series in weap.items():
        for field, tol in (("cooldown", 1.5), ("burstDelay", 1.5), ("chargeUp", 1.5), ("turnRate", 1.5),
                           ("damage", 1.5), ("fluxCost", 1.5), ("range", 1.12)):
            usual, worst = drift([w.get(field) for _, w in series])
            if worst > tol:
                bad = [(t, w.get(field)) for t, w in series if w.get(field) is not None and usual and
                       (w[field] <= 0 or max(w[field] / usual, usual / w[field]) > tol)]
                fl.add(f"weapon {field} drift", f"{key[0][:8]} mount {key[1]},{key[2]} {key[3]}: usual {usual}, "
                       f"{len(bad)}/{len(series)} off (e.g. t={bad[0][0]:.0f} {bad[0][1]:.4g})")
    # sustained dps outliers within a signature
    sig = collections.defaultdict(list)
    for key, series in weap.items():
        for t, w in series:
            if w.get("missile") is None:
                sig[(w.get("mode"), w.get("kind"), round(w.get("damage", 0)), w.get("burstSize"))].append((w.get("sustainedDps", 0), key, t))
    for s_, rows in sig.items():
        med = statistics.median(r[0] for r in rows)
        for dps, key, t in rows:
            if med > 0 and dps > 3 * med:
                fl.add("weapon dps > 3x its signature's median", f"{key[0][:8]} {s_[0]} {s_[1]} dmg {s_[2]}: {dps:.0f} vs {med:.0f} t={t:.0f}")
    # engines
    for sid, series in limits.items():
        for field in ("maxSpeed", "acceleration", "maxTurnRate"):
            vals = [r.get(field) for _, r in series]
            usual, _ = drift(vals)
            for t, r in series:
                v = r.get(field)
                if v is None or not usual:
                    continue
                if v <= 1.01 and usual > 5:
                    fl.add(f"engine {field} pinned at 1", f"{sid[:8]} t={t:.0f} usual {usual}")
                elif v > 1.8 * usual and (field != "maxSpeed" or v - usual > ZERO_FLUX_BOOST_ROOM):
                    # top speed: the zero-flux boost (+50, more with skills) on a slow ship isn't a capture fault
                    fl.add(f"engine {field} > 1.8x usual", f"{sid[:8]} t={t:.0f} {v:.0f} vs {usual}")
    # system timers
    for (sid, f), series in sysv.items():
        usual, worst = drift([v for _, v in series])
        if worst > 1.5:
            fl.add(f"{f} drift", f"{sid[:8]} usual {usual} worst x{worst:.2f}")
    out["fighters armed"] = f"{armed}/{fighters}" + (f" ({100 * armed / fighters:.0f}%)" if fighters else "")
    out["shooters with a lockout"] = f"{locked}/{shooters}"
    if fighters and armed < 0.5 * fighters:
        fl.add("fighters mostly unarmed", f"{armed}/{fighters}")
    if shooters > 200 and locked == 0:
        fl.add("no attack lockouts captured", f"0/{shooters}")


def check_planner(seed_dir, fl, out):
    last, start, maxhp = {}, {}, {}
    secs = rsecs = 0.0
    flips = 0
    lengths = []
    giveup = collections.Counter()
    parked = collections.defaultdict(float)
    run_len = collections.defaultdict(float)
    for r in ship_records(seed_dir):
        v = r.get("v3")
        if not v:
            continue
        tok = v.split()
        if len(tok) < 3 or tok[1] not in ("A", "R"):
            continue
        sid = r["id"]
        maxhp[sid] = max(maxhp.get(sid, 0), r.get("hp", 0))
        p = last.get(sid)
        last[sid] = (r["t"], tok[1])
        if not p or r["t"] - p[0] > 0.6:
            continue
        dt = r["t"] - p[0]
        secs += dt
        if p[1] == "R":
            rsecs += dt
        if p[1] != tok[1]:
            flips += 1
            if tok[1] == "A":
                lengths.append(r["t"] - start.get(sid, r["t"]))
            else:
                start[sid] = r["t"]
        healthy = r.get("hp", 0) >= 0.8 * maxhp[sid] and r.get("flux", 0) <= 0.3 * max(1, r.get("maxFlux", 1))
        if re.search(r"fail [0-9.]+ U\b", v) and healthy and not r.get("vent") and not r.get("ovl"):
            giveup[(sid, r.get("hull"))] += dt
        m = re.search(r" r(\d+) d(\d+)", v)
        still = m and math.hypot(r["vx"], r["vy"]) < 30 and int(m.group(2)) > int(m.group(1)) + 300 and \
            not r.get("vent") and not r.get("ovl")
        if still:
            parked[(sid, r.get("hull"), tok[1])] += dt
            run_len[sid] += dt
            if run_len[sid] >= 20 and run_len[sid] - dt < 20:
                fl.add(f"parked >= 20 s in a row ({tok[1]})", f"{sid[:8]} {r.get('hull')} from t={r['t'] - 20:.0f}")
        else:
            run_len[sid] = 0.0
    for (sid, hull), s_ in giveup.most_common():
        if s_ >= 5:
            fl.add("unsaveable while healthy", f"{sid[:8]} {hull}: {s_:.0f} s")
    if secs:
        parked_all = sum(parked.values())
        by_mode = collections.Counter()
        for (sid, hull, mode), s_ in parked.items():
            by_mode[mode] += s_
        lengths.sort()
        out["CAT ship-seconds"] = f"{secs:.0f}"
        out["retreating"] = f"{100 * rsecs / secs:.1f}%"
        out["retreat flips per ship-s"] = f"{flips / secs:.3f} (median retreat {lengths[len(lengths) // 2] if lengths else 0:.2f} s)"
        out["parked beyond range"] = f"{parked_all:.0f} s = {100 * parked_all / secs:.1f}% (A {by_mode['A']:.0f} s, R {by_mode['R']:.0f} s)"


def check_replay(replay_dir, seed_tag, fl):
    for f in glob.glob(os.path.join(replay_dir, f"*_{seed_tag}.txt")):
        lines = open(f, encoding="utf-8", errors="replace").read().splitlines()
        for i, line in enumerate(lines):
            if line.startswith("fire by shooter"):
                for row in lines[i + 1:i + 6]:
                    m = re.match(r"\s+(\w+)\s+(\w+ own \d)\s+n\s+(\d+)\s+sim\s+(\d+)\s+real\s+(\d+)", row)
                    if m and int(m.group(5)) > 0 and int(m.group(4)) > 1.5 * int(m.group(5)):
                        fl.add("sim fires > 1.5x real (top shooters)", f"{m.group(1)} {m.group(2)}: sim {m.group(4)} vs real {m.group(5)} per snapshot, n {m.group(3)}")
                break


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("runs", nargs="+")
    ap.add_argument("--every", type=int, default=1, help="read every Nth snapshot (default all)")
    ap.add_argument("--replay", help="a goldens/<label> folder of replays on these traces")
    ap.add_argument("--examples", type=int, default=3)
    a = ap.parse_args()
    total = collections.Counter()
    for run in a.runs:
        path = run if os.path.isdir(run) else os.path.join(runs_root(), run)
        if not os.path.isdir(path):
            matches = sorted(glob.glob(os.path.join(runs_root(), f"*{run}*")))
            path = matches[-1] if matches else path
        print(f"== {os.path.basename(path)}")
        for seed_dir in sorted(glob.glob(os.path.join(path, "traces", "seed*-cat-*"))):
            seed = os.path.basename(seed_dir).split("-")[0]
            fl, out = Flags(a.examples), {}
            check_capture(seed_dir, a.every, fl, out)
            check_planner(seed_dir, fl, out)
            if a.replay:
                check_replay(a.replay, "s" + seed[4:], fl)
            print(f"  {seed}: " + "; ".join(f"{k} {v}" for k, v in out.items()))
            for check, n in sorted(fl.n.items(), key=lambda kv: -kv[1]):
                total[check] += n
                print(f"    FLAG {check}: {n}")
                for e in fl.ex[check]:
                    print(f"         {e}")
    print("== totals: " + (", ".join(f"{k} {v}" for k, v in total.most_common()) if total else "no flags"))


if __name__ == "__main__":
    main()
