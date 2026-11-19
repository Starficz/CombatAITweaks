"""The sim-vs-real error of golden recordings (tools/golden/golden.py), summed over their seeds: the measure for
behaviour changes to the sim (docs/v3.5-refactor-plan.md 5b: keep a fix only if mean |sim - real| goes down).

    python tools/golden/errors.py LABEL [LABEL ...]      one column per recording

Rows (weighted by each seed's sample count, so the result is the mean over all ship-snapshots of all seeds):
  enemy deaths sim / real   the kill over-forecast (dealt audit, +10 s)
  enemy hull|armor|raw abs  mean |sim - real| per enemy ship-snapshot (dealt audit)
  plan dealt abs            CAT's published plan: dealt vs real, mean abs per CAT ship-snapshot
  fire abs                  damage each shooter fired, mean abs per ship-snapshot
  +10s vanilla|CAT ...      the model table at +10 s: hull, armor, raw landed abs, flux abs
"""
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import golden  # noqa: E402

NUM = r"([-+]?[0-9.]+)"


def seed_rows(text):
    out = {}  # key -> (value, weight)
    m = re.search(r"dealt audit \S+ \(\+10 s\), per CAT ship-snapshot n (\d+): .*?\| plan " + NUM + r" \| plan in armor points " +
                  NUM + r" \| real " + NUM + r" \| mean abs search " + NUM + " plan " + NUM, text)
    if m:
        n = int(m.group(1))
        out["plan dealt sim"] = (float(m.group(2)), n); out["plan dealt real"] = (float(m.group(4)), n)
        out["plan dealt abs"] = (float(m.group(6)), n)
    m = re.search(r"enemy ship-snapshots n (\d+) \(real deaths kept\): hull lost sim " + NUM + " real " + NUM + " abs " + NUM +
                  r" \| armor points sim " + NUM + " real " + NUM + " abs " + NUM + r".*?\| deaths sim (\d+) real (\d+) both (\d+) \| raw sim " +
                  NUM + " real " + NUM + " abs " + NUM, text)
    if m:
        n = int(m.group(1))
        out["enemy hull abs"] = (float(m.group(4)), n); out["enemy armor abs"] = (float(m.group(7)), n)
        out["enemy raw abs"] = (float(m.group(13)), n)
        out["enemy deaths sim"] = (float(m.group(8)), 0); out["enemy deaths real"] = (float(m.group(9)), 0)
        out["enemy deaths both"] = (float(m.group(10)), 0)
    m = re.search(r"fire by shooter \S+ \(\+10 s window\): sim (\d+) vs real (\d+) total; mean abs error (\d+) per ship-snapshot", text)
    if m:
        out["fired sim/real"] = (float(m.group(1)) / max(1.0, float(m.group(2))), 1)
        out["fire abs"] = (float(m.group(3)), 1)
    for grp, key in (("vanilla", "+10s vanilla"), ("CAT all", "+10s CAT")):
        m = re.search(r"\n  " + re.escape(grp) + r"\n(?:.*\n)*?    \+10\.0s n= *(\d+) .*?flux bias \S+ abs " + NUM +
                      r" \| hull lost f +" + NUM + " r +" + NUM + " abs +" + NUM + r" \| armor lost f +" + NUM + " r +" + NUM +
                      " abs +" + NUM + r" \| raw landed f +" + NUM + " r +" + NUM + " abs +" + NUM, text)
        if m:
            n = int(m.group(1))
            out[key + " flux abs"] = (float(m.group(2)), n)
            out[key + " hull abs"] = (float(m.group(5)), n)
            out[key + " armor abs"] = (float(m.group(8)), n)
            out[key + " raw abs"] = (float(m.group(11)), n)
    return out


ORDER = ["enemy deaths sim", "enemy deaths real", "enemy deaths both", "enemy hull abs", "enemy armor abs", "enemy raw abs",
         "plan dealt sim", "plan dealt real", "plan dealt abs", "fired sim/real", "fire abs",
         "+10s vanilla hull abs", "+10s vanilla armor abs", "+10s vanilla raw abs", "+10s vanilla flux abs",
         "+10s CAT hull abs", "+10s CAT armor abs", "+10s CAT raw abs", "+10s CAT flux abs"]


def summary(label):
    d = os.path.join(golden.golden_root(), label)
    acc = {}
    for f in sorted(os.listdir(d)):
        if not f.endswith(".txt"):
            continue
        for k, (v, w) in seed_rows(open(os.path.join(d, f), encoding="utf-8", errors="replace").read()).items():
            s = acc.setdefault(k, [0.0, 0.0, 0])
            if w:
                s[0] += v * w; s[1] += w
            else:
                s[0] += v; s[2] += 1
    res = {}
    for k, (s, w, c) in acc.items():
        res[k] = s / w if w else s
    return res


def main():
    labels = sys.argv[1:]
    cols = [summary(l) for l in labels]
    print("%-24s" % "" + "".join("%16s" % l[:16] for l in labels))
    for k in ORDER:
        if not any(k in c for c in cols):
            continue
        row = "%-24s" % k
        for c in cols:
            v = c.get(k)
            row += "%16s" % ("-" if v is None else ("%.3f" % v if abs(v) < 10 else "%.0f" % v))
        print(row)


if __name__ == "__main__":
    main()
