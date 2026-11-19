"""Combat AI Tweaks tuning report.

Reads the "TUNE" lines the tunebattle group writes (results.txt of one or more smoke runs) and compares CAT's rounds
with vanilla's on the same seeds: CAT's effect on the same fights.

Usage: python tune_report.py <run folder or results.txt> [...]

Vanilla rounds don't depend on CAT's settings, so every vanilla round of a seed is the baseline for that seed, at the
same combat speed (`speed=` on the round line; rounds without it ran at x1). CAT rounds are grouped by the settings
line of their run ("TUNE settings ...") and their speed. Per round, each side's FP-weighted damage
share: hull share lost (a destroyed ship counts fully) and the FP share of ships lost. Per seed, CAT minus vanilla
(means over the rounds of each): own loss (lower is better: survival first), enemy loss (higher is better), and the
exchange (enemy loss - own loss).
"""
import os
import re
import statistics
import sys
from collections import defaultdict

LINE = re.compile(r"TUNE seed=(\d+) mode=(\w+) time=(\d+) winner=(\w+) own=(\S+)/(\d+) ships (\d+) fp lost=(\d+) ships (\d+) fp "
                  r"hull=([\d.]+) armor=([\d.]+) retreated=(\d+) enemy=(\S+)/(\d+) ships (\d+) fp lost=(\d+) ships (\d+) fp "
                  r"hull=([\d.]+) armor=([\d.]+) retreated=(\d+)(?: fleets=(\S+))?(?: speed=([\d.]+))?"
                  r"(?: batches=([\d.]+)(?: batchms=(\d+))?)?")
SETTINGS = re.compile(r"TUNE settings (.*)")
PLAN = re.compile(r" planhold=([\d.]+) planmoves=(\d+)")
DOOM = re.compile(r" doomed=([\d.]+)")
POOLS = re.compile(r" dp=([\d.]+)/([\d.]+) hp=([\d.]+)/([\d.]+)")
REALX = re.compile(r" realx=([\d.]+)")
AUDIT = re.compile(r" audit=(\d+):([\d.]+):([\d.]+):([\d.]+) ov=(\d+)/(\d+)/(\d+) ret=(\d+)/(\d+) dumps=(\d+)")
DEFAULT = "(defaults, not logged)"


def rounds(paths):
    out = []
    for p in paths:
        f = os.path.join(p, "results.txt") if os.path.isdir(p) else p
        settings = DEFAULT
        with open(f, encoding="utf-8", errors="replace") as fh:
            for line in fh:
                s = SETTINGS.search(line)
                if s:
                    settings = s.group(1).strip()
                m = LINE.search(line)
                if not m:
                    continue
                g = m.groups()
                pm = PLAN.search(line)
                out.append(dict(seed=int(g[0]), mode=g[1], time=int(g[2]), winner=g[3],
                                own_faction=g[4], own_fp=int(g[6]), own_lost_fp=int(g[8]), own_hull=float(g[9]),
                                enemy_faction=g[12], enemy_fp=int(g[14]), enemy_lost_fp=int(g[16]), enemy_hull=float(g[17]),
                                fleets=g[20] or "", speed=float(g[21] or 1),
                                batches=float(g[22]) if g[22] else None, batch_ms=int(g[23]) if g[23] else None,
                                plan_hold=float(pm.group(1)) if pm else None,
                                plan_moves=int(pm.group(2)) if pm else None,
                                doomed=float(dm.group(1)) if (dm := DOOM.search(line)) else None,
                                pools=tuple(float(x) for x in pl.groups()) if (pl := POOLS.search(line)) else None,
                                audit=tuple(float(x) for x in au.groups()) if (au := AUDIT.search(line)) else None,
                                realx=float(rx.group(1)) if (rx := REALX.search(line)) else None,
                                settings=settings, source=f))
    return out


def mean(values):
    return statistics.mean(values) if values else float("nan")


def sd(values):
    return statistics.stdev(values) if len(values) > 1 else float("nan")


def show(r, label):
    print(f"{r['seed']:>5} {r['own_faction'] + ' v ' + r['enemy_faction']:<26} {label:<8} {r['winner']:<7} {r['time']:>4} "
          f"{r['own_hull']:>8.2f} {r['own_lost_fp'] / max(1, r['own_fp']):>7.2f} "
          f"{r['enemy_hull']:>10.2f} {r['enemy_lost_fp'] / max(1, r['enemy_fp']):>8.2f}")


def short(settings, base):
    """The settings that differ from [base] (both 'k=v k=v ...')."""
    if settings == DEFAULT or base is None or any("=" not in kv for kv in settings.split()):
        return settings
    b = dict(kv.split("=", 1) for kv in base.split())
    diff = [kv for kv in settings.split() if b.get(kv.split("=", 1)[0]) != kv.split("=", 1)[1]]
    return " ".join(diff) if diff else "defaults"


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    rs = rounds(sys.argv[1:])
    vanilla = defaultdict(list)  # (seed, speed) -> rounds
    cat = defaultdict(lambda: defaultdict(list))  # (settings, speed) -> seed -> rounds
    for r in rs:
        if r["mode"] == "vanilla":
            vanilla[(r["seed"], r["speed"])].append(r)
        elif r["mode"] == "cat":
            cat[(r["settings"], r["speed"])][r["seed"]].append(r)
        else:
            # "clone": vanilla AI on variants cloned as for CAT, the harness's control; compared with vanilla as CAT is
            cat[(f"{r['mode']} (vanilla AI, no CAT)", r["speed"])][r["seed"]].append(r)
    # the first settings seen with defaults is the reference for naming the others
    base = next((s for s, _ in cat if s != DEFAULT and "=" in s), None)

    header = (f"{'seed':>5} {'factions':<26} {'mode':<8} {'win':<7} {'time':>4} {'own hull':>8} {'own fp':>7} "
              f"{'enemy hull':>10} {'enemy fp':>8}")
    for speed in sorted({sp for _, sp in vanilla}):
        print(f"vanilla baseline, speed x{speed:g}")
        print(header)
        for seed, sp in sorted(vanilla):
            if sp != speed:
                continue
            for r in vanilla[(seed, sp)]:
                show(r, "vanilla")
            if len(vanilla[(seed, sp)]) > 1:
                own = [r["own_hull"] for r in vanilla[(seed, sp)]]
                print(f"      vanilla repeats: own loss sd {sd(own):.3f}")

    for (settings, speed), seeds in cat.items():
        print()
        label = "CAT" if "=" in settings or settings == DEFAULT else "control"
        print(f"{label}, speed x{speed:g}:", short(settings, base))
        print(header)
        d_own, d_enemy, d_exch = [], [], []
        d_dp, d_hp = [], []
        wins = defaultdict(int)
        for seed in sorted(seeds):
            for r in seeds[seed]:
                show(r, "cat")
                wins[r["winner"]] += 1
            if len(seeds[seed]) > 1:
                print(f"      CAT repeats: own loss sd {sd([r['own_hull'] for r in seeds[seed]]):.3f}")
            v = vanilla.get((seed, speed))
            if not v:
                continue
            c_own = mean([r["own_hull"] for r in seeds[seed]]); v_own = mean([r["own_hull"] for r in v])
            c_en = mean([r["enemy_hull"] for r in seeds[seed]]); v_en = mean([r["enemy_hull"] for r in v])
            d_own.append(c_own - v_own)
            d_enemy.append(c_en - v_en)
            d_exch.append((c_en - c_own) - (v_en - v_own))
            # the pool shift on deployment points and raw hull points, when both sides' rounds logged them
            if all(r.get("pools") for r in seeds[seed] + v):
                cp = [mean([r["pools"][k] for r in seeds[seed]]) for k in range(4)]
                vp = [mean([r["pools"][k] for r in v]) for k in range(4)]
                d_dp.append((cp[1] - cp[0]) - (vp[1] - vp[0]))
                d_hp.append((cp[3] - cp[2]) - (vp[3] - vp[2]))
            if len({r["fleets"] for r in seeds[seed] + v}) > 1:
                print(f"      note: seed {seed}'s fleets differ between rounds")
        n = sum(wins.values())
        print(f"rounds {n}: won {wins['player']}, lost {wins['enemy']}, time cap {wins['none']}")
        # CAT's decision rate: it aims for 10 batches per game second; well under that, the worker fell behind (too
        # fast a speed or too many games at once) and the rounds measured a CAT that decided less often than in play
        rates = [r["batches"] for rs_ in seeds.values() for r in rs_ if r["batches"] is not None]
        if rates:
            ms = [r["batch_ms"] for rs_ in seeds.values() for r in rs_ if r["batch_ms"]]
            print(f"CAT decision rate: mean {mean(rates):.1f} batches per game second (min {min(rates):.1f}; aims for 10), "
                  f"{mean(ms) if ms else 0:.0f} ms per batch")
            rx = [r["realx"] for rs_ in seeds.values() for r in rs_ if r.get("realx")]
            if rx:
                print(f"Real speed (game s per real s, dynamic speed): mean {mean(rx):.2f}, min {min(rx):.2f}")
        # the fleet plan search (fleetPlan=1): how often it told the ships following it to hold, and moves taken
        plans = [r for rs_ in seeds.values() for r in rs_ if r.get("plan_moves")]
        if plans:
            print(f"Fleet plan: told to hold {100 * mean([r['plan_hold'] for r in plans]):.0f}% of the time (mean over "
                  f"rounds), {mean([r['plan_moves'] for r in plans]):.0f} moves taken per round")
            doom = [r["doomed"] for r in plans if r.get("doomed") is not None]
            if doom:
                print(f"Commit plan: {100 * mean(doom):.1f}% of planned ship-batches doomed (retreating alone now still ends in trouble)")
        # the flight recorder's audit: per 3 s window and CAT ship, hull forecast against hull lost (shares of max
        # hull), the part never forecast, overloads, back-offs that closed in on the nearest enemy
        aud = [r["audit"] for rs_ in seeds.values() for r in rs_ if r.get("audit") and r["audit"][0] > 0]
        if aud:
            w = sum(a[0] for a in aud)
            print(f"Forecast audit: {w:.0f} windows; hull per window forecast {sum(a[1] for a in aud) / w:.4f}, "
                  f"actual {sum(a[2] for a in aud) / w:.4f}, never forecast {sum(a[3] for a in aud) / w:.4f}; "
                  f"overloads forecast {sum(a[4] for a in aud):.0f}, actual {sum(a[5] for a in aud):.0f} "
                  f"({sum(a[6] for a in aud):.0f} not forecast); back-offs closing {sum(a[7] for a in aud):.0f} of "
                  f"{sum(a[8] for a in aud):.0f}; dumps {sum(a[9] for a in aud):.0f}")
        for name, values, better in (("own loss", d_own, "lower is better"), ("enemy loss", d_enemy, "higher is better"),
                                     ("exchange", d_exch, "higher is better"),
                                     ("exch DP", d_dp, "on deployment points"), ("exch HP", d_hp, "on raw hull points")):
            if values:
                print(f"CAT - vanilla {name:<10} mean {mean(values):+.3f} (sd {sd(values):.3f}, n {len(values)}; {better})")


if __name__ == "__main__":
    main()
