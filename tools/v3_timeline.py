"""One v3 ship's prediction timeline against what happened (docs/v3-design.md §14).

    python tools/v3_timeline.py <trace folder> --deaths            # list ships that overloaded and died soon after
    python tools/v3_timeline.py <trace folder> <ship id prefix | hull> [--from T] [--to T]

Per planner snapshot in the window (the `v3s` records, traces from 2026-11-17 on), the snapshot's last bisection sim:
its retreat try and sim vent time, the trouble the judge found and the predicted overload (as game times), the
predicted flux level at +1/+2/+4 s against the real one, and the predicted position error at +2/+4 s. Then per ship
record: the frame AI's mode and search state, real flux, shield, vent, overload, hull, nearest enemy and how fast the
ship moves away from it.
"""
import argparse
import collections
import glob
import json
import math
import os


def load(folder):
    ships = collections.defaultdict(list)
    bytime = collections.defaultdict(list)
    preds = collections.defaultdict(list)  # snap time -> [v3s records]
    for f in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        for line in open(f, encoding="utf-8"):
            if line.startswith('{"k":"ship"'):
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                if r.get("ftr"):
                    continue
                ships[r["id"]].append(r)
                bytime[r["t"]].append(r)
            elif line.startswith('{"k":"v3s"'):
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                preds[r["snap"]].append(r)
    for rs in ships.values():
        rs.sort(key=lambda r: r["t"])
    return ships, bytime, preds


def at(rs, t):
    """The ship record nearest time t (None past its end)."""
    if not rs or t > rs[-1]["t"] + 0.3:
        return None
    return min(rs, key=lambda r: abs(r["t"] - t))


def deaths(ships, bytime):
    end = max(bytime)
    for sid, rs in ships.items():
        if "v3" not in rs[-1] or end - rs[-1]["t"] < 2:
            continue
        ov = [r["t"] for i, r in enumerate(rs) if r["ovl"] and (i == 0 or not rs[i - 1]["ovl"])]
        if ov and rs[-1]["t"] - ov[-1] < 6:
            print(f"{rs[0]['hull']:20} {sid[:8]}  overload {ov[-1]:7.2f}  died {rs[-1]['t']:7.2f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("folder")
    ap.add_argument("ship", nargs="?")
    ap.add_argument("--deaths", action="store_true")
    ap.add_argument("--from", dest="t0", type=float, default=None)
    ap.add_argument("--to", dest="t1", type=float, default=None)
    a = ap.parse_args()
    ships, bytime, preds = load(a.folder)
    if a.deaths or not a.ship:
        deaths(ships, bytime)
        return
    sid = next((s for s in ships if s.startswith(a.ship)), None) or \
        next((s for s, rs in ships.items() if rs[0]["hull"] == a.ship and "v3" in rs[-1]), None)
    if sid is None:
        raise SystemExit("no such ship")
    rs = ships[sid]
    t1 = a.t1 if a.t1 is not None else rs[-1]["t"]
    t0 = a.t0 if a.t0 is not None else t1 - 20
    mf = max(1, rs[0]["maxFlux"])
    hp0 = max(r["hp"] for r in rs)
    print(f"{rs[0]['hull']} {sid}  maxFlux {mf:.0f}  hull {hp0:.0f}")

    print("\nPREDICTIONS (last bisection sim per snapshot; times are game times)")
    print("  snap   sims  try    vent   trouble overload | flux+1 real  +2 real  +4 real | pos err +2  +4")
    for snap in sorted(preds):
        if not (t0 <= snap <= t1):
            continue
        bis = [p for p in preds[snap] if p["kind"] == "bis" and sid in p["ships"]]
        if not bis:
            continue
        p = max(bis, key=lambda p: p["sim"])
        s = p["ships"][sid]
        vent = [v for v in preds[snap] if v["kind"] == "vent" and sid in v["ships"] and "vc" in v["ships"][sid]]

        def g(x):
            return "   -  " if x is None or x < 0 else f"{snap + x:7.2f}"
        cells = []
        for k in (1, 2, 4):
            pf = s["fx"][k - 1] if len(s["fx"]) >= k else None
            r = at(rs, snap + k)
            cells.append(f"{pf if pf is not None else '-':>5} {r['flux'] / mf if r else float('nan'):5.2f}")
        errs = []
        for k in (2, 4):
            idx = k // 2 - 1
            r = at(rs, snap + k)
            if r and len(s["xy"]) >= 2 * idx + 2:
                errs.append(f"{math.hypot(s['xy'][2 * idx] - r['x'], s['xy'][2 * idx + 1] - r['y']):5.0f}")
            else:
                errs.append("    -")
        vt = f" vent test: {'ok' if vent[-1]['ships'][sid]['vc'] else 'fail'}" if vent else ""
        print(f"{snap:7.2f} {p['sim']:3}  {s['try'] if s['try'] < 0 else round(s['try'], 2):>5} {g(s['va'])} {g(s['tr'])} "
              f"{g(s['ov'])} | {cells[0]}  {cells[1]}  {cells[2]} | {errs[0]} {errs[1]}{vt}")

    print("\nREALITY (ship records)")
    print("   t     v3 (audit, mode, retreat in, search)          | flux hard sh vnt ovl hull% | nearest n<1500 away")
    for r in rs:
        if not (t0 <= r["t"] <= t1):
            continue
        en = [e for e in bytime[r["t"]] if e["own"] != r["own"] and e["own"] in (0, 1)]
        dd = sorted(((math.hypot(e["x"] - r["x"], e["y"] - r["y"]), e) for e in en), key=lambda x: x[0])
        near, ne = dd[0] if dd else (99999, None)
        n15 = sum(1 for d, _ in dd if d < 1500)
        away = 0.0
        if ne:
            ux, uy = (r["x"] - ne["x"]) / max(near, 1), (r["y"] - ne["y"]) / max(near, 1)
            away = r["vx"] * ux + r["vy"] * uy
        print(f"{r['t']:7.2f}  {r.get('v3', ''):45.45} | {r['flux'] / mf:.2f} {r['hard'] / mf:.2f}  {int(r['sh'])}  "
              f"{int(r['vent'])}   {int(r['ovl'])}  {r['hp'] / hp0 * 100:4.0f} | {near:6.0f} {n15:3d} {away:6.0f}")


if __name__ == "__main__":
    main()
