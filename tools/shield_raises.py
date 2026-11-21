"""shield_raises.py DIR [DIR...] (replay output folders with REPLAY_FACINGDUMP s<seed>.fdump files, base5 seeds):
CAT ships' shield raises and unfold misses, sim (the facing audit's raise audit: rz, ups, ru, mu) vs real (the trace, the same ship in the same 10 s), by hull class. Shares are of all raw
landing on the ship. Kinds: pre (nothing landed in the 1 s before the raise), react (something did), vent (within 0.25 s
of a vent), init (sim only: the snapshot's own shield still unfolding), ovl (of an overload). Real: the trace's ship
records (0.25 s apart; a raise is placed between the off and the on record) and hits; the sim: DefenseOutcome's raise
audit (raises, upSteps, rawUnfold, missUnfold) in the published plan's sim. Also hull lost per ship-snapshot, sim vs
real. TR below: the traces the dumps were replayed from (as tools/facing_offarc.py)."""
import bisect, collections, glob, json, os, sys
from multiprocessing import Pool
import math, re

TR = r"C:/Users/starf/AppData/Local/Packages/Claude_pzs8sxrjxfjjc/LocalCache/Local/starsector-smoke/work/combataitweaks/tune-runs/20261120-131014-p6-v35-base5/traces"


def ang(a):
    return (a + 180.0) % 360.0 - 180.0


def defs_of(folder):
    out = {}
    names = sorted({re.match(r"snap_(\d+)_", f).group(1) for f in os.listdir(folder) if f.startswith("snap_")})
    for n in names[::4]:
        parts = sorted(glob.glob(os.path.join(folder, f"snap_{n}_*.data")))
        try:
            o = json.loads("".join(open(p).read() for p in parts).splitlines()[0])
        except Exception:
            continue
        cls = {s["id"]: s["hullClass"] for s in o["ships"]}
        dd = o["inputs"]["defenses"]
        for d in (dd.values() if isinstance(dd, dict) else dd):
            i = d["shipId"]
            if i in out or i not in cls:
                continue
            out[i] = dict(kind=d["shield"], arc=d["shieldArc"], R=d["hitRadius"], cr=d["collisionRadius"], unf=d["unfoldTime"],
                          cls=cls[i], hull=(d.get("fit") or {}).get("hullId", "?"))
    return out



KINDS = ("pre", "react", "vent", "init", "ovl")


def real(seed):
    folder = [os.path.join(TR, x) for x in os.listdir(TR) if x.startswith(f"seed{seed}-")][0]
    defs = defs_of(folder)
    rec = collections.defaultdict(list); hits = collections.defaultdict(list); dmg = collections.defaultdict(list); cat = set()
    for f in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        for l in open(f):
            if l.startswith('{"k":"ship"') and '"v3"' in l:
                o = json.loads(l)
                if o.get("ftr"): continue
                cat.add(o["id"]); rec[o["id"]].append((o["t"], bool(o.get("sh")), 4 if o.get("ovl") else (2 if o.get("vent") else 0)))
            elif l.startswith('{"k":"hit"'):
                o = json.loads(l); hits[o["tgt"]].append((o["t"], o["raw"], bool(o.get("shield"))))
            elif l.startswith('{"k":"dmg"'):
                o = json.loads(l); dmg[o["tgt"]].append((o["t"], o.get("hl", 0.0)))
    out = {}
    for i in cat:
        d = defs.get(i)
        if not d: continue
        v = rec[i]; ts = [r[0] for r in v]; hs = sorted(hits.get(i, [])); ht = [h[0] for h in hs]
        unf = d["unf"]
        raises = []  # (time, kind)
        for k in range(1, len(v)):
            if v[k][1] and not v[k - 1][1]:
                t = 0.5 * (v[k - 1][0] + v[k][0])
                a = bisect.bisect_left(ht, t - 1.0); b = bisect.bisect_left(ht, t)
                kind = v[k - 1][2] if v[k - 1][2] else (1 if b > a else 0)
                raises.append((t, kind))
        rt = [r[0] for r in raises]
        rows = []  # (t, raw, up, miss, unfold kind or -1)
        for (t, raw, onsh) in hs:
            k = bisect.bisect_right(ts, t) - 1
            up = k >= 0 and t - ts[k] <= 0.6 and v[k][1]
            uk = -1
            if up:
                j = bisect.bisect_right(rt, t) - 1
                if j >= 0 and t - rt[j] < unf: uk = raises[j][1]
            rows.append((t, raw, up, up and not onsh, uk))
        out[i] = dict(rows=rows, raises=raises, rec=v, dmg=sorted(dmg.get(i, [])), unf=unf)
    return seed, out


def main(dirs):
    seeds = sorted({os.path.basename(f)[1:-6] for d in dirs for f in glob.glob(os.path.join(d, "s*.fdump"))})
    with Pool(len(seeds)) as p:
        R = dict(p.map(real, seeds))
    res = {}
    for di, d in enumerate(dirs):
        for f in glob.glob(os.path.join(d, "s*.fdump")):
            seed = os.path.basename(f)[1:-6]
            for l in open(f):
                o = json.loads(l); r = R[seed].get(o["id"])
                if r is None or "rz" not in o: continue
                a = res.setdefault(o["cls"], {"real": collections.Counter(), "sim": collections.defaultdict(collections.Counter)})
                s0, s1 = o["s"], o["s"] + 10
                if di == 0:
                    A = a["real"]; A["n"] += 1
                    for (t, raw, up, miss, uk) in r["rows"]:
                        if s0 < t <= s1:
                            A["raw"] += raw; A["up"] += raw * up; A["miss"] += raw * miss
                            if uk >= 0: A["ru" + str(uk)] += raw; A["mu" + str(uk)] += raw * miss
                    for (t, k) in r["raises"]:
                        if s0 < t <= s1: A["rz" + str(k)] += 1
                    A["ups"] += 0.25 * sum(1 for x in r["rec"] if s0 < x[0] <= s1 and x[1])
                    A["secs"] += 0.25 * sum(1 for x in r["rec"] if s0 < x[0] <= s1)
                    A["hl"] += sum(h for (t, h) in r["dmg"] if s0 < t <= s1)
                S = a["sim"][d]; S["n"] += 1
                S["raw"] += o["raw"]; S["up"] += o["up"]; S["miss"] += o["miss"]; S["hl"] += o["hl"]; S["ups"] += o["ups"]; S["secs"] += 10
                for k in range(len(o["rz"])):
                    S["rz" + str(k)] += o["rz"][k]; S["ru" + str(k)] += o["ru"][k]; S["mu" + str(k)] += o["mu"][k]
    def line(name, A):
        raw = max(1.0, A["raw"]); n = max(1, A["n"])
        rz = sum(A["rz" + str(k)] for k in range(5)); ru = sum(A["ru" + str(k)] for k in range(5)); mu = sum(A["mu" + str(k)] for k in range(5))
        return ("  %-14s n %5d raw/ss %6.0f hull/ss %5.0f | up time %.2f | miss/all %.3f | raises/10s %.2f (%s) | unfold raw %.3f miss %.3f (%s)" % (
            name[:14], A["n"], A["raw"] / n, A["hl"] / n, A["ups"] / max(1, A["secs"]), A["miss"] / raw, rz / n,
            " ".join("%s %.2f" % (KINDS[k], A["rz" + str(k)] / n) for k in range(5)), ru / raw, mu / raw,
            " ".join("%s %.3f" % (KINDS[k], A["mu" + str(k)] / raw) for k in range(5))))
    for cls in ("FRIGATE", "DESTROYER", "CRUISER", "CAPITAL"):
        a = res.get(cls)
        if not a: continue
        print(cls)
        print(line("real", a["real"]))
        for d in dirs:
            print(line(os.path.basename(d.rstrip("/")), a["sim"][d]))
        for d in dirs:
            print("  hull sim/real %-10s %.2f" % (os.path.basename(d.rstrip("/")), a["sim"][d]["hl"] / max(1, a["real"]["hl"])))


if __name__ == "__main__":
    main(sys.argv[1:])
