"""facing_budget.py TRACES_DIR: the facing budget of CAT ships from real traces (the 2026-11-20 facing work).

    python tools/facing_budget.py <run folder>/traces

(a) hits on CAT ships landing outside a raised shield (record sh=true, hit shield=false), raw and armor+hull lost, by
    shield kind and hull; plus an upper bound of what a better shield centre could have covered (per 1 s window, the
    centre that covers the most of that window's hits on the ship, front shields only: their centre is the facing).
(b) CAT ships' guns vs the plan target: per ship record, the ship's non-PD sustained dps whose slot arc covers the
    bearing to the plan target (in range), at the real facing vs the best facing; the same for vanilla's own target;
    and where CAT ships' landed raw went (plan target / vanilla's target / other).
(c) the hits outside a raised shield: time since the shield was raised, delivery, and the hit's bearing beyond the arc's
    edge (front: from the facing; omni: from the shield's facing). Hits inside the arc are the unfold and sampling share.
"""
import bisect, collections, glob, json, math, os, re, sys
from multiprocessing import Pool

ASIDE = ()


def ang(a):
    return (a + 180.0) % 360.0 - 180.0


def load_snaps(folder):
    """Per ship id: (shield kind, arc, radius, hull class, weapons[(slotAngle, arc, range, dps, hardpoint)])."""
    out = {}
    names = sorted({re.match(r"snap_(\d+)_", f).group(1) for f in os.listdir(folder) if f.startswith("snap_")})
    for n in names[::6]:
        parts = sorted(glob.glob(os.path.join(folder, f"snap_{n}_*.data")))
        try:
            o = json.loads("".join(open(p).read() for p in parts).splitlines()[0])
        except Exception:
            continue
        ships = {s["id"]: s for s in o["ships"]}
        dd = o["inputs"]["defenses"]
        defs = dd if isinstance(dd, dict) else {d["shipId"]: d for d in dd}
        sl = o["inputs"]["shooters"]
        for sh in (sl.values() if isinstance(sl, dict) else sl):
            i = sh["shipId"]
            if i in out or i not in ships or i not in defs:
                continue
            d = defs[i]; s = ships[i]
            ws = []
            for w in sh["weapons"]:
                if w.get("pd") or w.get("noAim") or w.get("sustainedDps", 0) <= 0:
                    continue
                ws.append((w["slotAngle"], w["arc"], w["range"], w["sustainedDps"], w.get("hardpoint", False)))
            out[i] = (d["shield"], d["shieldArc"], s["collisionRadius"], s["hullClass"], ws, s.get("maxTurnRate", 0))
    return out


def dps_in_arc(ws, rel, dist):
    """Dps of weapons whose arc covers ship-local bearing [rel] and reach [dist] (centre distance less target radius)."""
    tot = 0.0
    for (sa, arc, rng, dps, hp) in ws:
        if dist > rng:
            continue
        half = max(arc / 2.0, 5.0 if hp else 0.0)
        if abs(ang(rel - sa)) <= half:
            tot += dps
    return tot


def seed(folder):
    snaps = load_snaps(folder)
    rec = collections.defaultdict(list)  # id8 -> (t, x, y, f, sh, shf, cat_target8, mt8, hull)
    hits = []; dmgs = collections.defaultdict(list)
    cat = set(); radius = {}; hullname = {}
    for f in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        for l in open(f):
            if l.startswith('{"k":"ship"'):
                if '"ftr":true' in l:
                    continue
                o = json.loads(l); i = o["id"]
                m = re.search(r" @([0-9a-f]{8})", o.get("v3", "")) if "v3" in o else None
                if "v3" in o:
                    cat.add(i)
                hullname[i] = o.get("hull")
                rec[i].append((o["t"], o["x"], o["y"], o.get("f", 0.0), o.get("sh", False), o.get("shf"),
                               m.group(1) if m else None, (o.get("mt") or "")[:8], o.get("hp", 0)))
            elif l.startswith('{"k":"hit"'):
                o = json.loads(l)
                hits.append(o)
            elif l.startswith('{"k":"dmg"'):
                o = json.loads(l)
                dmgs[o["tgt"]].append((o["t"], o.get("ar", 0.0) + o.get("hl", 0.0)))
    times = {i: [r[0] for r in v] for i, v in rec.items()}
    by8 = {}
    for i in rec:
        by8.setdefault(i[:8], i)

    def at(i, t, tol=0.6):
        ts = times.get(i)
        if not ts:
            return None
        k = bisect.bisect_right(ts, t) - 1
        if k < 0 or t - ts[k] > tol:
            return None
        return rec[i][k]

    # (a) ------------------------------------------------------------------------------------------------
    A = collections.defaultdict(lambda: [0.0, 0.0, 0.0, 0.0, 0.0, 0.0])  # raw all, raw shield up, raw miss, lost miss, lost all, raw down
    win = collections.defaultdict(list)  # (id, int(t)) -> [(dir, raw, onShield)] for front shields while up
    dmg_t = {i: [d[0] for d in v] for i, v in dmgs.items()}
    used = set()
    for h in hits:
        i = h["tgt"]
        if i not in cat or i.startswith(ASIDE) or i not in snaps:
            continue
        r = at(i, h["t"])
        if r is None:
            continue
        kind = snaps[i][0]
        raw = h["raw"]
        # the armor + hull lost of the matching dmg record (same target, same time, first unused)
        lost = 0.0
        ts = dmg_t.get(i, [])
        k = bisect.bisect_left(ts, h["t"] - 1e-3)
        while k < len(ts) and ts[k] <= h["t"] + 1e-3:
            if (i, k) not in used:
                used.add((i, k)); lost = dmgs[i][k][1]; break
            k += 1
        for key in ("all", "kind " + kind, "hull " + str(hullname.get(i)) + " " + kind):
            a = A[key]
            a[0] += raw; a[4] += lost
            if r[4]:
                a[1] += raw
                if not h.get("shield"):
                    a[2] += raw; a[3] += lost
            else:
                a[5] += raw
        if r[4] and kind == "FRONT" and h.get("x") is not None:
            d = math.degrees(math.atan2(h["y"] - r[2], h["x"] - r[1]))
            win[(i, int(h["t"]))].append((d, raw, bool(h.get("shield")), r[3], lost))
    fix = collections.defaultdict(lambda: [0.0, 0.0, 0.0])  # raw missed actual, raw missed at the best centre, lost missed actual
    for (i, _), hs in win.items():
        arc = snaps[i][1]
        miss_actual = sum(x[1] for x in hs if not x[2])
        best = miss_actual
        for c in range(0, 360, 5):
            m = sum(x[1] for x in hs if abs(ang(x[0] - c)) > arc / 2.0)
            best = min(best, m)
        f = fix[hullname.get(i)]
        f[0] += miss_actual; f[1] += best; f[2] += sum(x[4] for x in hs if not x[2])

    # (b) ------------------------------------------------------------------------------------------------
    B = collections.defaultdict(float)
    for i in cat:
        if i.startswith(ASIDE) or i not in snaps:
            continue
        ws = snaps[i][4]
        if not ws:
            continue
        for r in rec[i][::4]:
            if not r[6]:
                continue
            ti = by8.get(r[6]); tr = at(ti, r[0], 0.3) if ti else None
            if tr is None:
                continue
            tr_rad = snaps.get(ti, (0, 0, 50))[2]
            dist = math.hypot(tr[1] - r[1], tr[2] - r[2]) - tr_rad
            bearing = math.degrees(math.atan2(tr[2] - r[2], tr[1] - r[1]))
            real = dps_in_arc(ws, ang(bearing - r[3]), dist)
            best = max(dps_in_arc(ws, ang(bearing - c), dist) for c in range(0, 360, 5))
            allrange = sum(w[3] for w in ws if dist <= w[2])
            B["n"] += 1; B["real"] += real; B["best"] += best; B["inrange"] += allrange; B["total"] += sum(w[3] for w in ws)
            diff = bool(r[7] and r[7] != r[6])
            B["diff_n"] += diff
            if diff:
                B["d_real"] += real; B["d_best"] += best
                mi = by8.get(r[7]); mr = at(mi, r[0], 0.3) if mi else None
                if mr is not None:
                    md = math.hypot(mr[1] - r[1], mr[2] - r[2]) - snaps.get(mi, (0, 0, 50))[2]
                    mb = math.degrees(math.atan2(mr[2] - r[2], mr[1] - r[1]))
                    B["d_mt"] += dps_in_arc(ws, ang(mb - r[3]), md); B["d_mtn"] += 1
            else:
                B["s_real"] += real; B["s_best"] += best
    # landed raw by CAT ships: plan target / vanilla's / other
    for h in hits:
        s = h.get("src")
        if not s or s not in cat or s.startswith(ASIDE) or h["tgt"] in cat:
            continue
        r = at(s, h["t"])
        if r is None or not r[6]:
            continue
        t8 = h["tgt"][:8]
        k = "both" if t8 == r[6] and t8 == r[7] else "plan" if t8 == r[6] else "vanilla" if t8 == r[7] else "other"
        B["land_" + k] += h["raw"]
        if r[7] and r[7] != r[6]:
            B["dland_" + k] += h["raw"]
    return dict(A), dict(fix), dict(B)


def misses(folder):
    snaps = load_snaps(folder)
    rec = collections.defaultdict(list); hits = []; cat = set()
    for f in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        for l in open(f):
            if l.startswith('{"k":"ship"') and '"v3"' in l:
                o = json.loads(l); cat.add(o["id"]); rec[o["id"]].append((o["t"], o["x"], o["y"], o.get("f", 0.0), o.get("sh", False), o.get("shf")))
            elif l.startswith('{"k":"hit"'):
                hits.append(json.loads(l))
    times = {i: [r[0] for r in v] for i, v in rec.items()}
    raised = {}
    for i, v in rec.items():
        last = -99; out = []
        for r in v:
            if not r[4]: last = r[0]
            out.append(last)
        raised[i] = out
    C = collections.Counter()
    for h in hits:
        i = h["tgt"]
        if i not in cat or i not in snaps: continue
        ts = times[i]; k = bisect.bisect_right(ts, h["t"]) - 1
        if k < 0 or h["t"] - ts[k] > 0.6: continue
        r = rec[i][k]
        if not r[4] or h.get("shield"): continue
        kind, arc = snaps[i][0], snaps[i][1]
        raw = h["raw"]; C["miss " + kind] += raw
        since = h["t"] - raised[i][k]
        C["%s since<0.5" % kind] += raw * (since < 0.5); C["%s since<1" % kind] += raw * (since < 1.0)
        C["%s del %s" % (kind, h.get("del"))] += raw
        if h.get("x") is not None:
            d = math.degrees(math.atan2(h["y"] - r[2], h["x"] - r[1]))
            c = r[5] if (kind == "OMNI" and r[5] is not None) else r[3]
            beyond = abs(ang(d - c)) - arc / 2.0
            b = "<0" if beyond < 0 else "<15" if beyond < 15 else "<45" if beyond < 45 else "<90" if beyond < 90 else ">=90"
            C["%s beyond %s" % (kind, b)] += raw
    return C


def main():
    tr = sys.argv[1]
    dirs = [os.path.join(tr, d) for d in sorted(os.listdir(tr)) if d.startswith("seed")]
    with Pool(len(dirs)) as p:
        res = p.map(seed, dirs)
    A = collections.defaultdict(lambda: [0.0] * 6); F = collections.defaultdict(lambda: [0.0] * 3); B = collections.Counter()
    for a, f, b in res:
        for k, v in a.items():
            A[k] = [x + y for x, y in zip(A[k], v)]
        for k, v in f.items():
            F[k] = [x + y for x, y in zip(F[k], v)]
        B.update(b)
    print("(a) hits on CAT ships: raw all | raw while shield up | raw outside the raised shield (share of up, of all) | "
          "armor+hull lost from those | armor+hull lost all")
    for k, a in sorted(A.items(), key=lambda kv: -kv[1][2]):
        if a[0] < 3000 and not k.startswith(("all", "kind")):
            continue
        print("  %-44s raw %8.0f up %8.0f miss %7.0f (%.3f of up, %.3f of all)  lost miss %7.0f  lost all %8.0f" % (
            k, a[0], a[1], a[2], a[2] / max(1, a[1]), a[2] / max(1, a[0]), a[3], a[4]))
    tot = [sum(v[j] for v in F.values()) for j in range(3)]
    print("front shields, per 1 s window: raw missed %.0f, at the best centre %.0f (recoverable <= %.0f raw, %.0f%%)" % (
        tot[0], tot[1], tot[0] - tot[1], 100 * (tot[0] - tot[1]) / max(1, tot[0])))
    for k, f in sorted(F.items(), key=lambda kv: -kv[1][0])[:10]:
        print("  %-24s missed %7.0f best %7.0f lost %7.0f" % (k, f[0], f[1], f[2]))
    n = max(1, B["n"])
    print("(b) per CAT ship record with a plan target (n %d): non-PD dps total %.0f, in range of the plan target %.0f, "
          "in arc at the real facing %.0f, at the best facing %.0f (real/best %.2f)" % (
              B["n"], B["total"] / n, B["inrange"] / n, B["real"] / n, B["best"] / n, B["real"] / max(1, B["best"])))
    dn = max(1, B["diff_n"]); sn = max(1, B["n"] - B["diff_n"])
    print("  vanilla's target differs %.2f of records: plan target in arc real %.0f best %.0f; vanilla's target in arc %.0f;"
          " same target: real %.0f best %.0f" % (B["diff_n"] / n, B["d_real"] / dn, B["d_best"] / dn, B["d_mt"] / max(1, B["d_mtn"]),
                                                  B["s_real"] / sn, B["s_best"] / sn))
    L = sum(B[k] for k in B if k.startswith("land_")); DL = sum(B[k] for k in B if k.startswith("dland_"))
    print("  CAT landed raw on enemy ships %.0f: " % L + ", ".join("%s %.2f" % (k[5:], B[k] / max(1, L)) for k in sorted(B) if k.startswith("land_")))
    print("  ... while vanilla's target differs (%.0f): " % DL + ", ".join("%s %.2f" % (k[6:], B[k] / max(1, DL)) for k in sorted(B) if k.startswith("dland_")))
    with Pool(len(dirs)) as p:
        C = collections.Counter()
        for c in p.map(misses, dirs):
            C.update(c)
    print("(c) hits outside a raised shield, share of the missed raw:")
    for kind in ("FRONT", "OMNI"):
        m = max(1.0, C["miss " + kind])
        print("  %s missed raw %.0f: " % (kind, m) + " ".join("%s %.2f" % (k[len(kind) + 1:], v / m) for k, v in sorted(C.items()) if k.startswith(kind + " ")))


if __name__ == "__main__":
    main()
