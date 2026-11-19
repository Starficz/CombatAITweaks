"""Combat AI Tweaks battle trace report.

Reads a trace written by runtime/TraceRecorder.kt (saves/common/cat_trace/<battle>/part_NNN.data, JSON lines)
and compares what CAT predicted with what happened.

Usage: python trace_report.py <trace folder> [--ship <id>] [--window 2] [--worst 8]
"""
import argparse
import bisect
import glob
import json
import math
import os
import statistics
from collections import defaultdict


def load(folder):
    records = []
    for path in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line:
                    try:
                        records.append(json.loads(line))
                    except json.JSONDecodeError:
                        pass  # a part cut off mid-write
    return records


def pct(values, q):
    if not values:
        return float("nan")
    v = sorted(values)
    return v[min(len(v) - 1, int(len(v) * q))]


class Trace:
    def __init__(self, records):
        self.by_kind = defaultdict(list)
        for r in records:
            self.by_kind[r["k"]].append(r)
        # ship positions by id: sorted times and records
        self.ship_times = defaultdict(list)
        self.ship_recs = defaultdict(list)
        for r in self.by_kind["ship"]:
            self.ship_times[r["id"]].append(r["t"])
            self.ship_recs[r["id"]].append(r)
        self.hulls = {r["id"]: r["hull"] for r in self.by_kind["ship"]}
        self.cat = sorted({r["id"] for r in self.by_kind["ship"] if "st" in r})
        self.hits = defaultdict(list)  # target -> hit records sorted by time
        # hits after a ship's last record are its own death explosion hitting its wreck: left out
        last_seen = {sid: times[-1] for sid, times in self.ship_times.items() if times}
        self.by_kind["hit"] = [r for r in self.by_kind["hit"] if r["t"] <= last_seen.get(r["tgt"], 1e9) + 0.05]
        for r in self.by_kind["hit"]:
            self.hits[r["tgt"]].append(r)
        self.hit_times = {k: [h["t"] for h in v] for k, v in self.hits.items()}

    def name(self, ship_id):
        if ship_id is None:
            return "?"
        return f"{self.hulls.get(ship_id, '?')}#{ship_id[-4:]}" if ship_id not in ("in flight",) else ship_id

    def ship_at(self, ship_id, t):
        times = self.ship_times.get(ship_id)
        if not times:
            return None
        i = bisect.bisect_left(times, t)
        best = None
        for j in (i - 1, i):
            if 0 <= j < len(times) and (best is None or abs(times[j] - t) < abs(times[best] - t)):
                best = j
        if best is None or abs(times[best] - t) > 0.3:
            return None
        return self.ship_recs[ship_id][best]

    def actual_hits(self, ship_id, t0, t1):
        times = self.hit_times.get(ship_id, [])
        a, b = bisect.bisect_left(times, t0), bisect.bisect_left(times, t1)
        return self.hits[ship_id][a:b]


def predicted_in_window(pred, t0, t1, bin_s=0.5):
    """Predicted raw damage per shooter|delivery between absolute times t0 and t1."""
    start = pred["start"]
    out = defaultdict(float)
    for key, bins in (pred.get("hits") or {}).items():
        for b, v in enumerate(bins):
            bt0 = start + b * bin_s
            bt1 = bt0 + bin_s
            overlap = max(0.0, min(t1, bt1) - max(t0, bt0))
            if overlap > 0:
                out[key] += v * overlap / bin_s
    return out


def damage_report(tr, ships, window, worst_n):
    print(f"\n== Damage: predicted (hold branch) vs actual raw damage per {window:.0f} s window ==")
    for sid in ships:
        preds = [p for p in tr.by_kind["pred"] if p["id"] == sid]
        if not preds:
            continue
        ratios, rows = [], []
        tot_pred, tot_act = defaultdict(float), defaultdict(float)
        last_window_end = -1e9
        end_time = max((r["t"] for r in tr.by_kind["ship"]), default=0)
        for p in preds:
            t0, t1 = p["t"], p["t"] + window
            if t1 > end_time:
                continue
            pw = predicted_in_window(p, t0, t1)
            pred_total = sum(pw.values())
            hits = tr.actual_hits(sid, t0, t1)
            act_total = sum(h["raw"] for h in hits)
            if pred_total > 100 or act_total > 100:
                ratios.append(act_total / pred_total if pred_total > 1 else float("inf"))
                rows.append((act_total - pred_total, p, pw, hits, pred_total, act_total))
            if t0 >= last_window_end:  # non-overlapping windows for the per-source totals
                last_window_end = t1
                for k, v in pw.items():
                    src, dl = k.rsplit("|", 1)
                    tot_pred[(src, dl)] += v
                for h in hits:
                    tot_act[(h.get("src") or "?", h["del"])] += h["raw"]
        if not ratios:
            print(f"{tr.name(sid)}: no windows with damage")
            continue
        finite = [r for r in ratios if math.isfinite(r)]
        over = sum(1 for r in ratios if r > 1.25)
        print(f"{tr.name(sid)}: {len(ratios)} windows; actual/predicted p10 {pct(finite, .1):.2f} median {pct(finite, .5):.2f} "
              f"p90 {pct(finite, .9):.2f}; actual > 1.25x predicted in {over} ({100 * over / len(ratios):.0f}%), "
              f"{len(ratios) - len(finite)} with damage but none predicted")
        keys = sorted(set(tot_pred) | set(tot_act), key=lambda k: -(tot_pred.get(k, 0) + tot_act.get(k, 0)))
        for k in keys[:12]:
            print(f"    {tr.name(k[0]):28s} {k[1]}  predicted {tot_pred.get(k, 0):8.0f}  actual {tot_act.get(k, 0):8.0f}")
        rows.sort(key=lambda r: -r[0])
        for gap, p, pw, hits, pt, at in rows[:worst_n]:
            if gap <= 0:
                break
            print(f"  under-predicted at t={p['t']:.1f} (prediction from {p['start']:.1f}): predicted {pt:.0f}, actual {at:.0f}")
            by = defaultdict(float)
            for h in hits:
                by[(h.get("src"), h["del"], h["type"])] += h["raw"]
            for (src, dl, ty), v in sorted(by.items(), key=lambda kv: -kv[1])[:5]:
                print(f"      actual    {tr.name(src):28s} {dl} {ty:15s} {v:7.0f}")
            for k, v in sorted(pw.items(), key=lambda kv: -kv[1])[:5]:
                src, dl = k.rsplit("|", 1)
                print(f"      predicted {tr.name(src):28s} {dl} {'':15s} {v:7.0f}")


def position_report(tr, ships):
    print("\n== Positions: committed enemies' predicted pursuit vs where they really were ==")
    for ahead in (1.0, 2.0, 5.0):
        errs, closer = [], 0
        reacted, reacted_closer = 0, 0
        causes, causes_closer = {}, {}
        for p in tr.by_kind["pred"]:
            if ships and p["id"] not in ships:
                continue
            idx = int(round(ahead / 0.5)) - 1
            me = tr.ship_at(p["id"], p["t"] + ahead)
            for eid, c in (p.get("committed") or {}).items():
                path = c.get("path")
                real = tr.ship_at(eid, p["start"] + ahead)
                if not path or idx >= len(path) or real is None or "ftr" in real:
                    continue
                px, py = path[idx][0], path[idx][1]
                errs.append(math.hypot(real["x"] - px, real["y"] - py))
                react = c.get("react")
                backing = react is not None and react["from"] <= ahead
                if backing:
                    reacted += 1
                    causes[react["cause"]] = causes.get(react["cause"], 0) + 1
                if me is not None:
                    pd = math.hypot(px - p["path"][idx][0], py - p["path"][idx][1]) if p.get("path") else None
                    rd = math.hypot(real["x"] - me["x"], real["y"] - me["y"])
                    if pd is not None and rd < pd - 100:
                        closer += 1
                        if backing:
                            reacted_closer += 1
                            causes_closer[react["cause"]] = causes_closer.get(react["cause"], 0) + 1
        if errs:
            print(f"  +{ahead:.0f} s: error median {statistics.median(errs):.0f}, p90 {pct(errs, .9):.0f} over {len(errs)}; "
                  f"enemy >100 closer than predicted in {closer} ({100 * closer / len(errs):.1f}%)")
            if reacted:
                print(f"         predicted backing off by then (plan 13.8): {reacted} {causes}, "
                      f">100 closer in {reacted_closer} ({100 * reacted_closer / reacted:.1f}%) {causes_closer}")


def pd_report(tr, ships):
    """Point defense (plan §14): the share of missiles aimed at CAT ships that were shot down, actual vs predicted.

    Actual: missiles whose guidance target was a CAT ship. Hit = a hit record carries its id; shot down = no hit,
    and its last sample had fewer hitpoints than its first (or it vanished well before its flight time ran out
    with hitpoints lost). Predicted: over the hold predictions, intercepted / (intercepted + arrived); every batch
    counts the missiles it sees, so it is an average share, not a missile count."""
    print("\n== Point defense: share of missiles at CAT ships shot down ==")
    cat = set(ships)
    tracks = defaultdict(list)
    for m in tr.by_kind["msl"]:
        # DEMs left out (as in the prediction): their drones fire from range, the missile itself never hits
        if m.get("tgt") in cat and "gorgon" not in (m.get("spec") or "") and "dem" not in (m.get("spec") or ""):
            tracks[m["id"]].append(m)
    hit_ids = set()
    for sid in ships:
        for h in tr.hits.get(sid, []):
            if h.get("mid"):
                hit_ids.add(h["mid"])
    fate = defaultdict(lambda: defaultdict(int))
    for mid, tr_ in tracks.items():
        spec = tr_[0].get("spec", "?")
        first_hp = tr_[0].get("hp")
        last_hp = tr_[-1].get("hp")
        if mid in hit_ids:
            fate[spec]["hit"] += 1
        elif first_hp is not None and last_hp is not None and last_hp < first_hp - 0.5:
            fate[spec]["down"] += 1
        else:
            fate[spec]["other"] += 1
    down = sum(f["down"] for f in fate.values())
    hit = sum(f["hit"] for f in fate.values())
    if not tracks:
        print("  no missiles aimed at CAT ships")
    else:
        share = down / (down + hit) if down + hit else 0.0
        print(f"  actual: {len(tracks)} missiles, {down} shot down, {hit} hit, "
              f"{sum(f['other'] for f in fate.values())} other (missed, expired, decoyed); shot down share {share:.2f}")
        for spec, f in sorted(fate.items(), key=lambda kv: -sum(kv[1].values())):
            print(f"    {spec:28s} down {f['down']:3d}  hit {f['hit']:3d}  other {f['other']:3d}")
    k = n = 0
    for p in tr.by_kind["pred"]:
        if p.get("id") in cat and "pdk" in p:
            k += p["pdk"]; n += p["pdn"]
    if k + n:
        print(f"  predicted (hold branch, summed over batches): intercepted {k}, arrived {n}; share {k / (k + n):.2f}")
    else:
        print("  predicted: no missiles in the hold predictions")


def missile_report(tr, ships):
    print("\n== Missiles: hits on CAT ships from missiles the predictor never saw ==")
    inputs = tr.by_kind["in"]
    in_times = [r["t"] for r in inputs]
    msl_by_id = defaultdict(list)
    for m in tr.by_kind["msl"]:
        msl_by_id[m["id"]].append(m)
    missed, seen = defaultdict(float), defaultdict(float)
    for sid in ships:
        for h in tr.hits.get(sid, []):
            if h["del"] != "M" or not h.get("mid"):
                continue
            track = msl_by_id.get(h["mid"], [])
            # was this missile in a predictor input batch while it flew? match by position at the batch time
            found = False
            for m in track:
                i = bisect.bisect_left(in_times, m["t"] - 0.15)
                for j in range(i, min(len(inputs), i + 3)):
                    for mm in inputs[j]["missiles"]:
                        if abs(inputs[j]["t"] - m["t"]) < 0.3 and math.hypot(mm[0] - m["x"], mm[1] - m["y"]) < 150:
                            found = True
                            break
                    if found:
                        break
                if found:
                    break
            spec = track[0]["spec"] if track else "?"
            (seen if found else missed)[spec] += h["raw"]
    for spec in sorted(set(missed) | set(seen)):
        print(f"  {spec:24s} damage from missiles seen by the predictor {seen.get(spec, 0):8.0f}, never seen {missed.get(spec, 0):8.0f}")
    if not missed and not seen:
        print("  no missile hits on CAT ships")


def vent_report(tr, ships):
    print("\n== Vents ==")
    for sid in ships:
        recs = tr.ship_recs.get(sid, [])
        venting, start, start_hp, reason = False, 0.0, 0.0, None
        for r in recs:
            if r.get("vent") and not venting:
                venting, start, start_hp, reason = True, r["t"], r.get("hp", 0), r.get("vt")
            elif venting and not r.get("vent"):
                venting = False
                hits = tr.actual_hits(sid, start, r["t"])
                raw = sum(h["raw"] for h in hits)
                print(f"  {tr.name(sid)} vented {start:.1f}-{r['t']:.1f}: hull {start_hp:.0f} -> {r.get('hp', 0):.0f}, "
                      f"raw damage taken {raw:.0f} | {reason}")


def move_report(tr, ships, changes_n):
    """Movement states (plan §8.6): time and hull lost in each, how often they change, and each change's reason."""
    print("\n== Movement states ==")
    for sid in ships:
        recs = [r for r in tr.ship_recs.get(sid, []) if r.get("st")]
        if not recs:
            continue
        time_in, hull_in = {}, {}
        changes = []
        for prev, r in zip(recs, recs[1:]):
            st = prev["st"]
            time_in[st] = time_in.get(st, 0.0) + r["t"] - prev["t"]
            hull_in[st] = hull_in.get(st, 0.0) + max(0.0, prev.get("hp", 0) - r.get("hp", 0))
            if r["st"] != st:
                changes.append(r)
        span = max(recs[-1]["t"] - recs[0]["t"], 1e-6)
        parts = ", ".join(f"{st} {t:.0f}s/-{hull_in.get(st, 0):.0f}hp" for st, t in sorted(time_in.items(), key=lambda x: -x[1]))
        print(f"  {tr.name(sid)}: {parts}; {len(changes)} changes ({len(changes) / span * 60:.0f}/min)")
        for r in changes[:changes_n]:
            print(f"    {r['t']:6.1f} -> {r['st']}: {r.get('mv') or ''}")


def shield_report(tr, ships):
    """Shield flicker (plan 13.9): time CAT held the shield down, hard flux drained, and what hit armor meanwhile."""
    print("\n== Shield drops (CAT holds the shield down) ==")
    for sid in ships:
        recs = tr.ship_recs.get(sid, [])
        periods, start = [], None
        for prev, r in zip(recs, recs[1:]):
            if r.get("shd") and start is None:
                start = prev
            elif not r.get("shd") and start is not None:
                periods.append((start, r))
                start = None
        if start is not None:
            periods.append((start, recs[-1]))
        keep = defaultdict(int)
        for r in recs:
            if r.get("shr"):
                why = r["shr"].split(":")[1].strip() if ":" in r["shr"] else r["shr"]
                why = "shield hit soon" if why.startswith("shield hit in") else why
                keep[why] += 1
        if keep:
            print(f"  {tr.name(sid)}: shield up with hard flux > 0.1, why: {dict(sorted(keep.items(), key=lambda x: -x[1]))}")
        if not periods:
            continue
        down = sum(b["t"] - a["t"] for a, b in periods)
        drained = sum(max(0.0, a.get("hard", 0) - b.get("hard", 0)) for a, b in periods)
        exposed, worst = 0.0, (0.0, None)
        for a, b in periods:
            # while held down, and the second after (the shield coming back up), until a vent or overload begins
            end = b["t"] + 1.0
            for r in recs:
                if a["t"] <= r["t"] <= end and (r.get("vent") or r.get("ovl")):
                    end = r["t"]
                    break
            raw = 0.0
            for h in tr.actual_hits(sid, a["t"], end):
                if h.get("shield"):
                    continue
                me = tr.ship_at(sid, h["t"])
                hx, hy = h.get("x"), h.get("y")
                if me is None or hx is None or hy is None or hx != hx:
                    continue
                # only the side a front shield covers (within 90 degrees of the facing)
                bearing = math.degrees(math.atan2(hy - me["y"], hx - me["x"]))
                off = abs((bearing - me["f"] + 180) % 360 - 180)
                if off <= 90:
                    raw += h["raw"]
            exposed += raw
            if raw > worst[0]:
                worst = (raw, a["t"])
        w = f", worst {worst[0]:.0f} at {worst[1]:.1f}s" if worst[1] is not None else ""
        print(f"  {tr.name(sid)}: {len(periods)} drops, {down:.0f}s down, hard flux drained {drained:.0f}, "
              f"raw damage off the shield while down (+1 s) {exposed:.0f}{w}")


def fleet_report(tr, worst_n):
    """The fleet forecast (the commit plan's, `plan` records) against what happened: positions, hull, overloads."""
    plans = tr.by_kind.get("plan", [])
    print("\n== Fleet forecast (commit plan) vs reality ==")
    if not plans:
        print("  no plan records (traces before 2026-11-16 21:30 don't have them)")
        return
    STEP = 0.25  # series sample spacing
    own = {}
    for r in tr.by_kind["ship"]:
        own[r["id"]] = r["own"]
    # positions: error at +1, +2, +5 s per side; CAT ships' nearest enemy, forecast vs real
    horizons = (1.0, 2.0, 5.0)
    err = {(side, h): [] for side in (0, 1) for h in horizons}
    near_diff = {h: [] for h in horizons}
    for p in plans:
        ships = [x for x in p["ships"] if "px" in x]
        for h in horizons:
            i = int(round(h / STEP)) - 1
            t = p["snap"] + h
            pred = {}
            real = {}
            for x in ships:
                if i >= len(x["px"]):
                    continue
                pred[x["id"]] = (x["px"][i], x["py"][i], x["own"])
                a = tr.ship_at(x["id"], t)
                if a is not None and a.get("hp", 1) > 0:
                    real[x["id"]] = (a["x"], a["y"])
            for sid, (px, py, o) in pred.items():
                if sid in real:
                    err[(o, h)].append(math.hypot(px - real[sid][0], py - real[sid][1]))
            for sid in tr.cat:
                if sid not in pred or sid not in real:
                    continue
                o = pred[sid][2]
                pe = min((math.hypot(pred[sid][0] - v[0], pred[sid][1] - v[1]) for k, v in pred.items() if v[2] != o), default=None)
                re_ = min((math.hypot(real[sid][0] - v[0], real[sid][1] - v[1]) for k, v in real.items()
                           if pred.get(k, (0, 0, o))[2] != o), default=None)
                if pe is not None and re_ is not None:
                    near_diff[h].append(re_ - pe)
    for side, name in ((0, "player side"), (1, "enemy")):
        print(f"  position error, {name}: " + "; ".join(
            f"+{h:.0f} s median {pct(err[(side, h)], .5):.0f} p90 {pct(err[(side, h)], .9):.0f}" for h in horizons if err[(side, h)]))
    for h in horizons:
        d = near_diff[h]
        if d:
            closer = sum(1 for v in d if v < -200) / len(d)
            print(f"  CAT ships' nearest enemy at +{h:.0f} s, real - forecast: median {pct(d, .5):+.0f}, p10 {pct(d, .1):+.0f}; "
                  f">200 closer than forecast {closer:.0%}")
    # hull and overloads over 3 s windows (non-overlapping), per side
    W = 3.0
    iw = int(round(W / STEP)) - 1
    tot = {side: [0.0, 0.0, 0.0, 0, 0, 0] for side in (0, 1)}  # pred, actual, under, ov pred, ov actual, ov unforecast
    rows = []
    last = -1e9
    for p in plans:
        if p["snap"] < last + W:
            continue
        last = p["snap"]
        t0, t1 = p["snap"], p["snap"] + W
        for x in p["ships"]:
            a0, a1 = tr.ship_at(x["id"], t0), tr.ship_at(x["id"], t1)
            if a0 is None:
                continue
            hp0 = a0.get("hp", 0)
            hp1 = a1.get("hp", 0) if a1 is not None else 0.0
            hl = x.get("hl") or []
            ph = hl[min(iw, len(hl) - 1)] if hl else 0.0
            ah = max(0.0, hp0 - hp1)
            o = x["own"]
            tot[o][0] += ph; tot[o][1] += ah; tot[o][2] += max(0.0, ah - ph)
            pov = 0 <= x.get("ov", -1) <= W
            aov = any(r.get("ovl") for r in tr.ship_recs.get(x["id"], []) if t0 < r["t"] <= t1) and not a0.get("ovl")
            tot[o][3] += pov; tot[o][4] += aov; tot[o][5] += aov and not pov
            if x["id"] in tr.cat and ah - ph > 0:
                rows.append((ah - ph, x, p, ph, ah, t0, t1))
    for side, name in ((0, "player side"), (1, "enemy")):
        pr, ac, un, op, oa, ou = tot[side]
        print(f"  hull per 3 s window, {name}: forecast {pr:.0f}, actual {ac:.0f}, never forecast {un:.0f}; "
              f"overloads forecast {op}, actual {oa} ({ou} not forecast)")
    # who hits CAT's ships: raw damage the forecast had each shooter put on them over the horizon, against what landed,
    # by shooter hull (non-overlapping 10 s windows; plan records with "src" only)
    H = 10.0
    pred_by, act_by = defaultdict(float), defaultdict(float)
    last = -1e9
    for p in plans:
        if p["snap"] < last + H:
            continue
        mine = [x for x in p["ships"] if x["id"] in tr.cat and "src" in x]
        if not mine:
            continue
        last = p["snap"]
        for x in mine:
            for sid, v in x["src"].items():
                pred_by[tr.hulls.get(sid, sid)] += v
            for hh in tr.actual_hits(x["id"], p["snap"], p["snap"] + H):
                act_by[(tr.hulls.get(hh.get("src"), "?"), hh["del"])] += hh["raw"]
    if pred_by or act_by:
        print("  damage on CAT ships by shooter (10 s windows), forecast vs actual raw:")
        hulls = defaultdict(float)
        for (hull, dl), v in act_by.items():
            hulls[hull] += v
        for hull in sorted(set(hulls) | set(pred_by), key=lambda h: -(hulls.get(h, 0) + pred_by.get(h, 0)))[:12]:
            parts = ", ".join(f"{dl} {v:.0f}" for (hh_, dl), v in sorted(act_by.items(), key=lambda kv: -kv[1]) if hh_ == hull)
            print(f"    {hull:24s} forecast {pred_by.get(hull, 0):8.0f}  actual {hulls.get(hull, 0):8.0f}  ({parts})")
    rows.sort(key=lambda r: -r[0])
    for gap, x, p, ph, ah, t0, t1 in rows[:worst_n]:
        print(f"  {tr.name(x['id'])} {t0:.1f}-{t1:.1f}: hull forecast {ph:.0f}, actual {ah:.0f} "
              f"(plan from {p['snap']:.1f}: retreat {x.get('r', -1)}, vent {x.get('vent', -1)}, overload {x.get('ov', -1)})")
        by = defaultdict(float)
        for hh in tr.actual_hits(x["id"], t0, t1):
            by[(hh.get("src"), hh["del"], hh["type"])] += hh["raw"]
        for (src, dl, ty), v in sorted(by.items(), key=lambda kv: -kv[1])[:4]:
            print(f"      {tr.name(src):28s} {dl} {ty:15s} {v:7.0f}")


def fire_report(tr):
    """Damage fired (`fire` records) against damage that landed on ships (`hit`), per side and delivery."""
    fires = tr.by_kind.get("fire", [])
    print("\n== Fired vs landed (on ships) ==")
    if not fires:
        print("  no fire records (traces before 2026-11-16 23:20 don't have them)")
        return
    cat = set(tr.cat)
    own = {}
    for r in tr.by_kind["ship"]:
        own[r["id"]] = r["own"]
    side_of = lambda sid: "CAT" if sid in cat else ("vanilla" if sid in own else "?")
    fired = defaultdict(float)
    for f in fires:
        sd = side_of(f["id"])
        fired[(sd, "proj")] += f.get("proj", 0)
        fired[(sd, "beam")] += f.get("beam", 0)
    landed = defaultdict(float)
    for h in tr.by_kind["hit"]:
        src = h.get("src")
        if not src or src not in own:
            continue
        kind = "beam" if h["del"] == "B" else ("proj" if h["del"] in ("P", "M") else None)
        if kind is None:
            continue
        friendly = own.get(h["tgt"]) == own.get(src)
        landed[(side_of(src), kind, "own side" if friendly else "enemy")] += h["raw"]
    for sd in ("CAT", "vanilla"):
        for kind in ("proj", "beam"):
            fr = fired[(sd, kind)]
            le = landed[(sd, kind, "enemy")]; lf = landed[(sd, kind, "own side")]
            if fr <= 0:
                continue
            print(f"  {sd:8s} {kind:4s}: fired {fr:9.0f}, landed on enemy ships {le:9.0f} ({le / fr:4.0%}), on own side {lf:7.0f} ({lf / fr:4.0%})")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("folder")
    ap.add_argument("--ship", action="append")
    ap.add_argument("--window", type=float, default=2.0)
    ap.add_argument("--worst", type=int, default=6)
    ap.add_argument("--changes", type=int, default=8, help="state changes listed per ship")
    a = ap.parse_args()
    tr = Trace(load(a.folder))
    ships = a.ship or tr.cat
    counts = {k: len(v) for k, v in tr.by_kind.items()}
    end = max((r["t"] for r in tr.by_kind["ship"]), default=0)
    print(f"trace {a.folder}: {end:.0f} s, CAT ships {[tr.name(s) for s in tr.cat]}, records {counts}")
    fleet_report(tr, a.worst)
    fire_report(tr)
    damage_report(tr, ships, a.window, a.worst)
    position_report(tr, ships)
    missile_report(tr, ships)
    pd_report(tr, ships)
    vent_report(tr, ships)
    move_report(tr, ships, a.changes)
    shield_report(tr, ships)


if __name__ == "__main__":
    main()
