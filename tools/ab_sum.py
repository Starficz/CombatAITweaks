"""Summarises replay outputs (<prefix>_seedN.txt, from tools/replay.ps1) for an A/B: per seed and weighted totals at
+10 s for CAT, vanilla and own-side vanilla ships. Two kinds of number, both needed:
- bias: mean(sim) vs mean(real) (hull lost f / r, nearest-enemy and flux bias, fire sim/real, system uses): whether
  the sim is off one way (the reasons to fix);
- error: mean(|sim - real|) per ship-snapshot (pos err, hull abs, nearest abs, flux abs): how wrong a single forecast
  is, which offsetting errors can't hide (the A/B accuracy measure).
Usage: python -I ab_sum.py <prefix> <model[,model...]>  (in the folder holding the outputs)."""
import re, collections, sys

GROUPS = ["CAT all", "vanilla", "own-vanilla"]
FIELDS = {  # name: (regex on the +10 s row, scale)
    "pos": (r"pos err +(\d+)",),
    "nb": (r"nearest enemy bias +([+-]?\d+)",),
    "na": (r"nearest enemy bias +[+-]?\d+ abs +(\d+)",),
    "fb": (r"flux bias ([+-]?[\d.]+)",),
    "fa": (r"flux bias [+-]?[\d.]+ abs ([\d.]+)",),
    "hf": (r"hull lost f +(\d+)",),
    "hr": (r"hull lost f +\d+ r +(\d+)",),
    "ha": (r"hull lost f +\d+ r +\d+ abs +(\d+)",),
    "aa": (r"armor lost f +\d+ r +\d+ abs +(\d+)",),
    "rwa": (r"raw landed f +\d+ r +\d+ abs +(\d+)",),
    "fia": (r"fired f +\d+ r +\d+ abs +(\d+)",),
    "lda": (r", landed f +\d+ r +\d+ abs +(\d+)",),
    "ovw": (r"wrong +([\d.]+)%",),
}
tot = collections.defaultdict(lambda: collections.defaultdict(float))
sysu = collections.defaultdict(lambda: [0.0, 0.0, 0.0])
PRE = sys.argv[1]; MODELS = sys.argv[2].split(",")
SEEDS = [int(x) for x in sys.argv[3].split(",")] if len(sys.argv) > 3 else [1, 2, 4, 5, 6, 8]
print("seed model         | group        n     pos  hull f/r  |err| | nearest bias |err| | flux bias |err|")
for seed in SEEDS:
    try: txt = open(f"{PRE}_seed{seed}.txt", encoding="utf-8", errors="replace").read()
    except OSError: print(seed, "missing"); continue
    for m in MODELS:
        parts = txt.split(f"== model {m}\n")
        if len(parts) < 2: print(seed, m, "missing"); continue
        blk = parts[1].split("== model")[0]
        for grp in GROUPS:
            g = re.search(rf"  {re.escape(grp)}\n(?:    .*\n)*?    \+10\.0s n= *(\d+)(.*)\n", blk)
            if not g: continue
            n = int(g.group(1)); line = g.group(2)
            row = {}
            for k, (rx,) in FIELDS.items():
                v = re.search(rx, line)
                if v: row[k] = float(v.group(1))
            t = tot[(m, grp)]; t["n"] += n
            for k, v in row.items(): t[k] += v * n; t[k + "#"] += n
            gv = lambda k, f="%5.0f": (f % row[k]) if k in row else "    -"
            print(f"{seed} {m:13s}| {grp:12s} {n:5d} {gv('pos')}  {gv('hf','%4.0f')}/{gv('hr','%4.0f')} {gv('ha','%4.0f')} | {gv('nb','%+5.0f')} {gv('na','%4.0f')} | {gv('fb','%+.2f')} {gv('fa','%.2f')}")
        fb = re.search(rf"fire by shooter {re.escape(m)} \(\+10 s window\): sim (\d+) vs real (\d+)", txt)
        if fb:
            fs, fr = map(int, fb.groups()); tot[(m, "fire")]["s"] += fs; tot[(m, "fire")]["r"] += fr
        for k, s, r, n, ab in re.findall(rf"  {re.escape(m)}\|(\S+ own \d(?: CAT)?) +sim +([\d.]+) real +([\d.]+) +n +(\d+)(?: +abs +([\d.]+))?", txt):
            n = float(n); a = sysu[(m, k)]; a[0] += float(s) * n; a[1] += float(r) * n; a[2] += n
            if ab:
                if len(a) < 4: a.append(0.0)
                a[3] += float(ab) * n

print("\nweighted totals (+10 s): error = mean |sim - real| per ship-snapshot; bias = mean(sim) - mean(real)")
for (m, g), t in sorted(tot.items()):
    if g == "fire": print(f"  {m:13s} fire sim/real {t['s'] / max(1, t['r']):.2f}"); continue
    a = lambda k: t[k] / t[k + "#"] if t[k + "#"] else float("nan")
    print(f"  {m:13s} {g:12s} n {t['n']:6.0f}  error: pos {a('pos'):5.0f} hull {a('ha'):4.0f} armor {a('aa'):4.0f} raw {a('rwa'):5.0f}"
          f" fired {a('fia'):5.0f} landed {a('lda'):5.0f} nearest {a('na'):4.0f} flux {a('fa'):.2f} new-overload wrong {a('ovw'):4.1f}%"
          f"  | bias: hull {a('hf'):4.0f}/{a('hr'):4.0f} nearest {a('nb'):+5.0f} flux {a('fb'):+.2f}")
print("\nsystem uses per ship-snapshot within 10 s: sim vs real, mean abs error")
for (m, k), a in sorted(sysu.items()):
    ab = f" abs {a[3] / a[2]:.2f}" if len(a) > 3 else ""
    print(f"  {m:13s} {k:28s} sim {a[0] / a[2]:.2f} real {a[1] / a[2]:.2f} n {a[2]:.0f}{ab}")
