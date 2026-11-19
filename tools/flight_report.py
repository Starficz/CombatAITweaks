"""Flight-recorder dumps of a tuning run, per CAT setting: where the damage the forecast missed came from.

usage: python tools/flight_report.py RUN_DIR [--base "k=v ..."]

Reads RUN_DIR/flights (the dispatcher moves each round's dumps there). A dump's 15 s buffer holds every ship's state
every 0.1 s (0.2 s before the last 3 s), CAT's decision lines, the landed fleet forecasts and every hit. Each dump is
labelled with its round's settings (the trigger line), so its chunks (_p1, _p2) are read together.

Per setting it prints:
- dumps by kind;
- in the trigger windows (hull_unforecast / overload_unforecast / death), the armor+hull damage the triggering ship took
  by source (ship guns, DEM drones, fighters) and by what the ship was doing (venting, overloaded, shield possible);
- in all buffers (each hit once per round), the armor+hull damage CAT's side and the enemy took, by source and mode;
- CAT's vent starts by the flux before the vent (low-flux vents: the commit plan's floor should remove them);
- the plan's schedule for the triggering ship at its window (advance, retreat due, vent due).
The settings are shown as the difference from what all rounds share.
"""
import sys, os, glob, json, re, bisect
from collections import Counter, defaultdict

FLUX_BINS = [(0.05, "<5%"), (0.2, "5-20%"), (0.5, "20-50%"), (9, ">=50%")]


def flux_bin(fx):
    for lim, name in FLUX_BINS:
        if fx < lim:
            return name


def src_kind(src):
    if not src:
        return "none"
    if src.startswith("f:dem_drone"):
        return "DEM"
    if src.startswith("f:"):
        return "fighter"
    if src.startswith("m:"):
        return "module"
    return "ship"


def load(run):
    """{dump base: (kind, settings, lines)} with the chunks joined."""
    parts = defaultdict(list)
    for p in glob.glob(os.path.join(run, "flights", "*.data")):
        name = os.path.basename(p)
        m = re.match(r"(.*_(\d\d)_([a-z_]+?))(_p(\d+))?\.data$", name)
        if not m:
            continue
        parts[m.group(1)].append((int(m.group(5) or 0), p, m.group(3)))
    out = {}
    for base, ps in parts.items():
        ps.sort()
        lines = []
        for _, p, _k in ps:
            with open(p, encoding="utf-8", errors="replace") as fh:
                lines.extend(fh.read().splitlines())
        if not lines or not lines[0].startswith('{"k":"trigger"'):
            continue
        trig = json.loads(lines[0])
        out[base] = (ps[0][2], trig, lines)
    return out


def short(settings, common):
    d = [kv for kv in settings.split() if kv not in common]
    return " ".join(d) if d else "(base)"


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    dumps = {}
    for run in args:
        dumps.update(load(run))
    if not dumps:
        print("no dumps")
        return
    all_settings = [t["settings"] for _, t, _ in dumps.values()]
    common = set(all_settings[0].split())
    for s in all_settings[1:]:
        common &= set(s.split())

    per = defaultdict(lambda: defaultdict(Counter))
    seen_hits = set()
    seen_vents = set()
    rounds = defaultdict(set)
    for base, (kind, trig, lines) in dumps.items():
        label = short(trig["settings"], common)
        rnd = re.match(r"(.*)_\d\d_", os.path.basename(base)).group(1)
        rounds[label].add(rnd)
        P = per[label]
        P["kinds"][kind] += 1
        states = defaultdict(list)
        plans = []
        hits = []
        prev = {}
        for ln in lines[1:]:
            if ln.startswith('{"k":"s"'):
                try:
                    d = json.loads(ln)
                except ValueError:
                    continue
                states[d["id"]].append((d["t"], d))
                pv = prev.get(d["id"])
                prev[d["id"]] = d
                if pv and d["v"] and not pv["v"]:
                    key = (rnd, d["id"], round(d["t"], 1))
                    if key not in seen_vents:
                        seen_vents.add(key)
                        P["vents" + str(d["own"])][flux_bin(pv["fx"])] += 1
            elif ln.startswith('{"k":"hit"'):
                try:
                    hits.append(json.loads(ln))
                except ValueError:
                    pass
            elif ln.startswith('{"k":"plan"'):
                try:
                    plans.append(json.loads(ln))
                except ValueError:
                    pass
        times = {k: [x[0] for x in v] for k, v in states.items()}

        def state_at(ship, t):
            st = states.get(ship)
            if not st:
                return None
            i = bisect.bisect_right(times[ship], t) - 1
            return st[i][1] if i >= 0 else None

        def mode(d):
            if d is None:
                return "?"
            if d.get("o"):
                return "overloaded"
            if d.get("v"):
                return "venting"
            return "flux~0" if d.get("fx", 1) < 0.02 else "shield possible"

        # all buffers: each hit once per round
        for h in hits:
            key = (rnd, h["t"], h["tgt"], h.get("src"), h.get("ar"), h.get("hl"), h.get("sh"))
            if key in seen_hits:
                continue
            seen_hits.add(key)
            d = state_at(h["tgt"], h["t"])
            if d is None:
                continue
            ah = (h.get("ar") or 0) + (h.get("hl") or 0)
            side = d["own"]
            P["all_src%d" % side][src_kind(h.get("src"))] += ah
            P["all_mode%d" % side][mode(d)] += ah
            P["all_sh%d" % side]["shield"] += h.get("sh") or 0
            P["all_sh%d" % side]["armor+hull"] += ah
        # the trigger window
        if kind in ("hull_unforecast", "overload_unforecast", "death"):
            ship = trig["ship"]
            m = re.search(r"window from ([\d.]+)", trig.get("detail", ""))
            t0 = float(m.group(1)) if m else trig["t"] - 3
            t1 = trig["t"]
            for h in hits:
                if h["tgt"] != ship or not (t0 <= h["t"] <= t1):
                    continue
                ah = (h.get("ar") or 0) + (h.get("hl") or 0)
                P["win_src"][src_kind(h.get("src"))] += ah
                P["win_mode"][mode(state_at(ship, h["t"]))] += ah
            p0 = None
            for p in plans:
                if p["t"] <= t0 + 0.01:
                    p0 = p
            mine = p0 and next((x for x in p0["ships"] if x["id"] == ship), None)
            if not mine:
                P["win_plan"]["no plan for it"] += 1
            else:
                age = t0 - p0["snap"]
                r, v = mine.get("r", -1), mine.get("vent", -1)
                if v is not None and v >= 0 and v <= age + 3:
                    P["win_plan"]["vent due in window"] += 1
                elif r is not None and r >= 0 and r <= age + 3:
                    P["win_plan"]["retreat due in window"] += 1
                elif r is None or r < 0:
                    P["win_plan"]["advance all horizon"] += 1
                else:
                    P["win_plan"]["retreat later"] += 1

    def shares(c):
        t = sum(c.values()) or 1
        return ", ".join(f"{k} {v / t:.0%}" for k, v in c.most_common())

    print(f"common settings: {len(common)} keys; per setting below (dumps are capped at 5 per round)\n")
    for label in sorted(per):
        P = per[label]
        print(f"== {label}  ({len(rounds[label])} rounds with dumps)")
        print(f"   dumps: {dict(P['kinds'])}")
        if P["win_src"]:
            print(f"   trigger windows, armor+hull by source: {shares(P['win_src'])}  (total {sum(P['win_src'].values()):.0f})")
            print(f"   trigger windows, by ship mode:        {shares(P['win_mode'])}")
            print(f"   plan at the window:                    {dict(P['win_plan'])}")
        for side, name in ((0, "CAT side"), (1, "enemy")):
            src = P["all_src%d" % side]
            if src:
                sh = P["all_sh%d" % side]
                tot = sh["shield"] + sh["armor+hull"]
                print(f"   all buffers, {name}: armor+hull {sum(src.values()):.0f} (shields took {sh['shield'] / max(tot, 1):.0%} of all);"
                      f" by source {shares(src)}; by mode {shares(P['all_mode%d' % side])}")
        for side, name in ((0, "CAT side"), (1, "enemy")):
            v = P["vents%d" % side]
            if v:
                print(f"   vent starts, {name}: {sum(v.values())}: " + ", ".join(f"{b} {v[b]}" for _, b in FLUX_BINS))
        print()


if __name__ == "__main__":
    main()
