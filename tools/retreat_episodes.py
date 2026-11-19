"""Whole-fleet retreats in a battle trace: stretches where most of CAT's ships back off at once, and what the commit
plan said then.

usage: python tools/retreat_episodes.py TRACE_FOLDER [--share 0.7] [--min 2]

An episode: at least --share of CAT's live ships that are in contact (an enemy within 2500) are in BACK_OFF,
DISENGAGE or VENTING, for at least --min seconds. For each: the newest plan record before it (its age; per ship the
retreat time from its snapshot, vent time, and `why` when recorded), the ships' flux and hard flux, how many vented
during it, and how long they stayed back.
"""
import sys, os, math, argparse
from collections import defaultdict, Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import trace_report as tr_mod

BACK = {"BACK_OFF", "DISENGAGE", "VENTING"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("folder")
    ap.add_argument("--share", type=float, default=0.7)
    ap.add_argument("--min", type=float, default=2.0)
    a = ap.parse_args()
    tr = tr_mod.Trace(tr_mod.load(a.folder))
    cat = set(tr.cat)
    by_t = defaultdict(list)
    for r in tr.by_kind["ship"]:
        if r.get("ftr"):
            continue
        by_t[round(r["t"], 2)].append(r)
    times = sorted(by_t)
    plans = tr.by_kind.get("plan", [])
    plan_t = [p["t"] for p in plans]
    import bisect

    series = []  # (t, share back, n in contact, states)
    for t in times:
        rs = by_t[t]
        enemies = [r for r in rs if r["id"] not in cat and r.get("hp", 1) > 0]
        mine = [r for r in rs if r["id"] in cat and r.get("hp", 1) > 0]
        contact = []
        for m in mine:
            d = min((math.hypot(m["x"] - e["x"], m["y"] - e["y"]) for e in enemies if e["own"] != m["own"]), default=1e9)
            if d < 2500:
                contact.append(m)
        if len(contact) < 3:
            series.append((t, 0.0, len(contact), []))
            continue
        back = [m for m in contact if m.get("st") in BACK]
        series.append((t, len(back) / len(contact), len(contact), contact))

    episodes = []
    start = None
    for t, share, n, contact in series:
        if share >= a.share:
            if start is None:
                start = t
        elif start is not None:
            if t - start >= a.min:
                episodes.append((start, t))
            start = None
    print(f"{a.folder}: {len(episodes)} whole-fleet retreats (>= {a.share:.0%} of CAT ships in contact backing off, "
          f">= {a.min:.0f} s); plan records {len(plans)}")
    for s0, s1 in episodes:
        i = bisect.bisect_right(plan_t, s0) - 1
        p = plans[i] if i >= 0 else None
        rs = [x for x in series if s0 <= x[0] <= s0 + 0.3]
        contact = rs[0][3] if rs else []
        vented = set()
        for t, share, n, c in series:
            if s0 <= t <= s1:
                for m in c:
                    if m.get("vent"):
                        vented.add(m["id"])
        fl = [m["flux"] / max(m["maxFlux"], 1) for m in contact]
        hf = [m["hard"] / max(m["maxFlux"], 1) for m in contact]
        print(f"\n  {s0:.1f}-{s1:.1f} s ({s1 - s0:.1f} s): {len(contact)} CAT ships in contact; flux mean {sum(fl) / max(len(fl), 1):.2f}, "
              f"hard {sum(hf) / max(len(hf), 1):.2f}; vented during it: {len(vented)}")
        if p is None:
            print("    no plan record before it")
            continue
        print(f"    newest plan: landed {s0 - p['t']:.2f} s before, snapshot {s0 - p['snap']:.2f} s before")
        reasons = Counter()
        for x in p["ships"]:
            if x["id"] not in cat:
                continue
            r = x.get("r", -1)
            age = s0 - p["snap"]
            state = "advance" if r is None or r < 0 else ("retreat now" if r <= age + 0.5 else f"retreat at +{r - age:.1f}s")
            why = x.get("why", "?")
            reasons[(state if not state.startswith("retreat at") else "retreat later", why.split("@")[0])] += 1
        for (state, why), k in reasons.most_common():
            print(f"      {k:2d} ships: plan {state:14s} why {why}")


if __name__ == "__main__":
    main()
