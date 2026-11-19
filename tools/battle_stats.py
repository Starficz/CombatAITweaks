"""The flight recorder's battle summaries (flights/<job>_00_stats.data), per mode and CAT setting, both sides.

usage: python tools/battle_stats.py RUN_DIR [RUN_DIR...]

Each CAT or vanilla round writes one summary: ship-seconds per side (all; in contact, an enemy ship within 2000;
then overloaded, venting, hard-flux bands, shield on, CAT states / vanilla backing off), armor+hull taken by the
target's mode, state, source and 30 s period, hull and shield damage taken. Side 0 is CAT's (the player side, vanilla
in vanilla rounds), side 1 the vanilla enemy.
"""
import sys, os, re, json
from collections import defaultdict

ROUND = re.compile(r"job=(\S+) TUNE seed=(\d+) mode=(\w+)")


def rounds(run):
    settings = None
    out = []
    with open(os.path.join(run, "results.txt"), encoding="utf-8", errors="replace") as fh:
        for line in fh:
            if "TUNE settings" in line:
                settings = line.split("TUNE settings", 1)[1].strip()
                continue
            m = ROUND.search(line)
            if not m:
                continue
            p = os.path.join(run, "flights", m.group(1) + "_00_stats.data")
            if not os.path.exists(p):
                continue
            with open(p, encoding="utf-8") as sf:
                stats = json.load(sf)
            out.append(dict(job=m.group(1), seed=int(m.group(2)), mode=m.group(3), settings=settings or "", stats=stats))
    return out


def main():
    rs = []
    for run in sys.argv[1:]:
        rs += rounds(run)
    if not rs:
        print("no summaries yet")
        return
    cat_settings = [r["settings"] for r in rs if r["mode"] == "cat"]
    common = set(cat_settings[0].split()) if cat_settings else set()
    for s in cat_settings[1:]:
        common &= set(s.split())

    def label(r):
        if r["mode"] != "cat":
            return r["mode"]
        d = [kv for kv in r["settings"].split() if kv not in common]
        return "cat " + (" ".join(d) if d else "(base)")

    groups = defaultdict(list)
    for r in rs:
        groups[label(r)].append(r)

    for lab in sorted(groups):
        g = groups[lab]
        S = defaultdict(float)
        for r in g:
            for k, v in r["stats"].items():
                S[k] += v
        n = len(g)
        print(f"== {lab}: {n} rounds (seeds {sorted(r['seed'] for r in g)})")
        for side, name in ((0, "player side" + (" (CAT)" if lab.startswith("cat") else "")), (1, "enemy (vanilla)")):
            c = S[f"s{side}.contact"] or 1.0
            ah = S[f"d{side}.overloaded"] + S[f"d{side}.venting"] + S[f"d{side}.other"]
            print(f"  {name}: contact {S[f's{side}.contact'] / n:6.0f} ship-s/round of {S[f's{side}.all'] / n:6.0f}; in contact: "
                  f"overloaded {S[f's{side}.overloaded'] / c:5.1%}, venting {S[f's{side}.venting'] / c:5.1%}, shield on {S[f's{side}.shieldOn'] / c:4.0%}; "
                  f"hard flux <.2 {S[f's{side}.hf0'] / c:4.0%} .2-.5 {S[f's{side}.hf2'] / c:4.0%} .5-.8 {S[f's{side}.hf5'] / c:4.0%} >=.8 {S[f's{side}.hf8'] / c:4.0%}")
            print(f"     taken per round: armor+hull {ah / n:7.0f} (hull {S[f'h{side}'] / n:6.0f}), shield {S[f'sh{side}'] / n:7.0f}; "
                  f"armor+hull per contact ship-s {ah / c:5.1f}; of it overloaded {S[f'd{side}.overloaded'] / max(ah, 1):4.0%}, "
                  f"venting {S[f'd{side}.venting'] / max(ah, 1):4.0%}")
            srcs = {k.split(".", 2)[2]: v for k, v in S.items() if k.startswith(f"d{side}.src.")}
            print("     by source: " + ", ".join(f"{k} {v / max(ah, 1):.0%}" for k, v in sorted(srcs.items(), key=lambda x: -x[1])))
            sts = {k.split(".", 2)[2]: v for k, v in S.items() if k.startswith(f"s{side}.st.")}
            if sts:
                dst = {k.split(".", 2)[2]: v for k, v in S.items() if k.startswith(f"d{side}.st.")}
                print("     states in contact (time / armor+hull taken): " + ", ".join(
                    f"{k} {v / c:.0%}/{dst.get(k, 0) / max(ah, 1):.0%}" for k, v in sorted(sts.items(), key=lambda x: -x[1])))
            per = sorted((int(k.split(".p")[1]), v) for k, v in S.items() if k.startswith(f"d{side}.p"))
            if per:
                print("     armor+hull per 30 s period: " + " ".join(f"{v / n:.0f}" for _, v in per))
        print()


if __name__ == "__main__":
    main()
