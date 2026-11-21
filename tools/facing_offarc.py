"""facing_offarc.py DIR [DIR...] (replay output folders with REPLAY_FACINGDUMP s<seed>.fdump files, base5 seeds): off-arc raw on CAT ships by hull class, sim (facing audit dump, published plan's sim, 10 s)
vs real (the trace's hits on the same ship in the same 10 s): share of all incoming raw that landed while the shield
was up but outside it, and of the raw while up; for the sim also the share of those misses from inside the full arc
(the shield still unfolding). TR below: the traces the dumps were replayed from."""
import bisect, collections, glob, json, os, sys
from multiprocessing import Pool
TR = r"C:/Users/starf/AppData/Local/Packages/Claude_pzs8sxrjxfjjc/LocalCache/Local/starsector-smoke/work/combataitweaks/tune-runs/20261120-131014-p6-v35-base5/traces"

def real(seed):
    d = [x for x in os.listdir(TR) if x.startswith(f"seed{seed}-")][0]
    rec = collections.defaultdict(list); hits = collections.defaultdict(list); cat = set()
    for f in sorted(glob.glob(os.path.join(TR, d, "part_*.data"))):
        for l in open(f):
            if l.startswith('{"k":"ship"') and '"v3"' in l:
                o = json.loads(l); cat.add(o["id"]); rec[o["id"]].append((o["t"], o.get("sh", False)))
            elif l.startswith('{"k":"hit"'):
                o = json.loads(l); hits[o["tgt"]].append((o["t"], o["raw"], bool(o.get("shield"))))
    out = {}
    for i in cat:
        ts = [r[0] for r in rec[i]]; hs = sorted(hits.get(i, []))
        rows = []
        for (t, raw, onsh) in hs:
            k = bisect.bisect_right(ts, t) - 1
            up = k >= 0 and t - ts[k] <= 0.6 and rec[i][k][1]
            rows.append((t, raw, up, up and not onsh))
        out[i] = rows
    return seed, out

if __name__ == "__main__":
    dirs = sys.argv[1:]
    seeds = sorted({os.path.basename(f)[1:-6] for d in dirs for f in glob.glob(os.path.join(d, "s*.fdump"))})
    with Pool(len(seeds)) as p: R = dict(p.map(real, seeds))
    print("%-10s %6s | %-34s" % ("class", "n", "real: miss/all  miss/up") + "".join(" | %-24s" % (os.path.basename(d) + ": miss/all miss/up") for d in dirs))
    res = {}
    for di, d in enumerate(dirs):
        for f in glob.glob(os.path.join(d, "s*.fdump")):
            seed = os.path.basename(f)[1:-6]
            for l in open(f):
                o = json.loads(l); hs = R[seed].get(o["id"])
                if hs is None: continue
                a = res.setdefault(o["cls"], {"n": 0, "rall": 0.0, "rup": 0.0, "rmiss": 0.0, "s": collections.defaultdict(lambda: [0.0, 0.0, 0.0, 0.0])})
                if di == 0:
                    a["n"] += 1
                    for (t, raw, up, miss) in hs:
                        if o["s"] < t <= o["s"] + 10:
                            a["rall"] += raw; a["rup"] += raw * up; a["rmiss"] += raw * miss
                s = a["s"][d]; s[0] += o["raw"]; s[1] += o["up"]; s[2] += o["miss"]; s[3] += o.get("missU", 0.0)
    for cls in ("FRIGATE", "DESTROYER", "CRUISER", "CAPITAL"):
        a = res.get(cls)
        if not a: continue
        line = "%-10s %6d | real %.3f %.3f (raw %8.0f)  " % (cls, a["n"], a["rmiss"] / max(1, a["rall"]), a["rmiss"] / max(1, a["rup"]), a["rall"])
        for d in dirs:
            s = a["s"][d]; line += " | %.3f %.3f unfold %.2f" % (s[2] / max(1, s[0]), s[2] / max(1, s[1]), s[3] / max(1, s[2]))
        print(line)
