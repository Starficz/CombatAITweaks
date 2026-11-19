"""Vents and overloads in battle traces, CAT's side against the vanilla side: were ships caught out venting?

usage: python tools/vent_stats.py TRACE_FOLDER [TRACE_FOLDER...]

Per side, over all the traces given: vents (count, flux at the start), hull and armor lost from a vent's start until
1 s after it ends (the shield back up), vents that lost more than 2% of max hull or 5% of their armor in that time
("caught out"), and overloads (count, hull and armor lost while overloaded).
"""
import sys, os
from collections import defaultdict

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import trace_report as tm


def main():
    S = {side: defaultdict(float) for side in ("CAT", "vanilla")}
    flux_at = {side: [] for side in ("CAT", "vanilla")}
    for folder in sys.argv[1:]:
        tr = tm.Trace(tm.load(folder))
        cat = set(tr.cat)
        dmg = defaultdict(list)
        for d in tr.by_kind["dmg"]:
            dmg[d["tgt"]].append(d)
        for sid, recs in tr.ship_recs.items():
            if not recs or recs[0].get("ftr"):
                continue
            side = "CAT" if sid in cat else "vanilla"
            maxhp = max(r.get("hp", 0) for r in recs) or 1
            ds = dmg.get(sid, [])

            def lost(t0, t1):
                h = a = 0.0
                for d in ds:
                    if t0 <= d["t"] <= t1:
                        h += d["hl"]; a += d["ar"]
                return h, a

            i = 1
            while i < len(recs):
                r, p = recs[i], recs[i - 1]
                if r.get("vent") and not p.get("vent"):
                    j = i
                    while j < len(recs) and recs[j].get("vent"):
                        j += 1
                    t0, t1 = r["t"], (recs[j]["t"] if j < len(recs) else recs[-1]["t"]) + 1.0
                    h, a = lost(t0, t1)
                    S[side]["vents"] += 1
                    S[side]["vent hull"] += h
                    S[side]["vent armor"] += a
                    S[side]["caught"] += (h > 0.02 * maxhp) or (a > 300)
                    flux_at[side].append(p["flux"] / max(p.get("maxFlux", 1), 1))
                    i = j
                    continue
                if r.get("ovl") and not p.get("ovl"):
                    j = i
                    while j < len(recs) and recs[j].get("ovl"):
                        j += 1
                    h, a = lost(r["t"], recs[min(j, len(recs) - 1)]["t"])
                    S[side]["overloads"] += 1
                    S[side]["ovl hull"] += h
                    S[side]["ovl armor"] += a
                    i = j
                    continue
                i += 1
    print(f"{len(sys.argv) - 1} battles")
    for side in ("CAT", "vanilla"):
        x = S[side]
        fl = sorted(flux_at[side])
        med = fl[len(fl) // 2] if fl else 0
        n = x["vents"] or 1
        print(f"  {side:8s} vents {x['vents']:4.0f} (median flux at start {med:.2f}), hull lost in vents {x['vent hull']:7.0f}, "
              f"armor {x['vent armor']:7.0f}, caught out {x['caught']:3.0f} ({x['caught'] / n:.0%}); overloads {x['overloads']:3.0f}, "
              f"hull lost overloaded {x['ovl hull']:7.0f}, armor {x['ovl armor']:7.0f}")


if __name__ == "__main__":
    main()
