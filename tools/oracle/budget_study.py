"""Budget adequacy for the draft-3 search (brief B): regret curves against a gold standard, the gold-vs-gold noise
floor, and the stop reasons. Reads the search's decision logs (SearchLog.kt, "k":"dec" lines, gzip or plain).

    python tools/oracle/budget_study.py --gold G.jsonl.gz [--gold2 G2.jsonl.gz] --run 250=R250.jsonl.gz --run 500=... [--out DIR]
    python tools/oracle/budget_study.py --estimate STATES SIMS MS_PER_SIM [THREADS]

A decision is one choice with valued arms, keyed by (time, fight, ship, what):
- "ch:<channel>@<node>": a bandit node (the arms' mean values; chosen = its best);
- "release": attack (0) or release (its paired gain on attacking; chosen = kept or not);
- "line": the ship's final ranks (chosen only: valued when the gold raced the same line, else counted unvalued).
Convergence: per budget the share of fight decisions whose passes converged (vs ran out of budget) and mean passes.
Per budget: regret = the gold value of the gold choice - the gold value of this budget's choice (decisions the gold
valued both for), gap-weighted agreement with the gold (weight: the gold's best - second-best gap), and counts.
The noise floor is the same for two gold runs on disjoint salts. Stops: the share of races that ran out of budget
with the winner uncertain, with their margin / SE, by what and state type.
Nothing here runs a sim.
"""
import argparse
import gzip
import json
import math
import os
import sys
from collections import Counter, defaultdict


def lines(path):
    op = gzip.open if path.endswith(".gz") else open
    with op(path, "rt", encoding="utf-8") as f:
        for ln in f:
            ln = ln.strip()
            if ln:
                d = json.loads(ln)
                if d.get("k") == "dec":
                    yield d


def decisions(path):
    """{key: (arms {arm: value}, chosen)}, the stops, and per fight decision (its stop, its passes)."""
    out, stops, conv = {}, [], []
    for d in lines(path):
        base = (round(d["t"], 2), d["fight"])
        for b in d.get("bandits", []):
            # the draft-3 passes log each arm's paired gain on the incumbent (mean null): valued by the gain
            arms = {a[0]: (a[3] if a[3] is not None else a[6]) for a in b["arms"] if (a[3] if a[3] is not None else a[6]) is not None}
            out[base + (b["id"], "ch:%s@%d" % (b["ch"], b["node"]))] = (arms, b["best"])
        for r in d.get("release", []):
            arms = {"attack": 0.0}
            if r["gain"] is not None:
                arms["release"] = r["gain"]
            out[base + (r["id"], "release")] = (arms, "release" if r["kept"] else "attack")
        for l in d.get("lines", []):
            out[base + (l["id"], "line")] = ({}, ",".join(str(x) for x in l["ranks"]))
        for s in d.get("diag", {}).get("stops", []):
            stops.append(s)
        conv.append((d.get("stop", ""), len(d.get("passes", []))))
    return out, stops, conv


def conv_row(conv):
    """Convergence of the passes: the share of fight decisions converged, by budget, and mean passes."""
    if not conv:
        return "convergence: no pass logs"
    c = Counter(s for s, _ in conv)
    return "convergence: %d fight decisions, converged %.1f %%, budget %.1f %%, pass cap %.1f %%, mean passes %.2f" % (
        len(conv), 100.0 * c["converged"] / len(conv), 100.0 * c["budget"] / len(conv), 100.0 * c["passes"] / len(conv),
        sum(n for _, n in conv) / len(conv))


def compare(gold, other):
    """Regret and gap-weighted agreement of [other]'s choices against [gold]'s values."""
    reg, n_val, n_unval, agree_w, w_sum, agree, n_cmp = 0.0, 0, 0, 0.0, 0.0, 0, 0
    for k, (garms, gch) in gold.items():
        if k not in other:
            continue
        och = other[k][1]
        n_cmp += 1
        same = och == gch
        agree += same
        if garms and gch in garms:
            vals = sorted(garms.values(), reverse=True)
            gap = vals[0] - vals[1] if len(vals) > 1 else 0.0
            w_sum += gap
            agree_w += gap if same else 0.0
            if och in garms:
                reg += garms[gch] - garms[och]
                n_val += 1
            else:
                n_unval += 1
        else:
            n_unval += 1
    return {
        "n": n_cmp, "agree": agree / n_cmp if n_cmp else float("nan"),
        "gapW": agree_w / w_sum if w_sum > 0 else float("nan"),
        "regret": reg / n_val if n_val else float("nan"), "valued": n_val, "unvalued": n_unval,
    }


def stop_table(stops):
    c = Counter((s[1], s[5]) for s in stops)
    budget = [s for s in stops if s[1] == "budget"]
    rows = ["stops: %d races, %d out of budget (%.1f %%)" % (len(stops), len(budget), 100.0 * len(budget) / max(1, len(stops)))]
    by = defaultdict(list)
    for s in budget:
        what = s[0].split(" ")[0]
        by[(what, s[5])].append(abs(s[2]) / s[3] if s[3] else float("inf"))
    for (what, st), z in sorted(by.items()):
        z = sorted(z)
        rows.append("  budget  %-10s %-12s n %4d  |margin|/SE median %.2f" % (what, st, len(z), z[len(z) // 2]))
    for (end, st), n in sorted(c.items()):
        rows.append("  %-7s %-12s %d" % (end, st, n))
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--gold")
    ap.add_argument("--gold2")
    ap.add_argument("--run", action="append", default=[], help="BUDGET=PATH")
    ap.add_argument("--out")
    ap.add_argument("--estimate", nargs="+", type=float, help="STATES SIMS MS_PER_SIM [THREADS]")
    a = ap.parse_args()
    if a.estimate:
        states, sims, ms = a.estimate[:3]
        threads = a.estimate[3] if len(a.estimate) > 3 else 8
        cpu_h = states * sims * ms / 1000.0 / 3600.0
        print("estimate: %d states x %d sims x %.1f ms = %.1f CPU-h, %.1f h wall on %d threads" % (states, sims, ms, cpu_h, cpu_h / threads, threads))
        return 0
    if not a.gold:
        ap.error("--gold or --estimate")
    gold, gstops, gconv = decisions(a.gold)
    rows = []
    if a.gold2:
        g2, _, _ = decisions(a.gold2)
        f = compare(gold, g2)
        rows.append(("floor", f))
    for spec in a.run:
        b, p = spec.split("=", 1)
        d, st, cv = decisions(p)
        rows.append((b, compare(gold, d)))
        print("[%s] %s" % (b, conv_row(cv)))
        for r in stop_table(st):
            print("[%s] %s" % (b, r))
    print("%-8s %6s %7s %7s %10s %7s %8s" % ("budget", "n", "agree", "gapW", "regret", "valued", "unvalued"))
    for b, r in rows:
        print("%-8s %6d %7.3f %7.3f %10.4f %7d %8d" % (b, r["n"], r["agree"], r["gapW"], r["regret"], r["valued"], r["unvalued"]))
    for r in stop_table(gstops):
        print("[gold] %s" % r)
    print("[gold] %s" % conv_row(gconv))
    if a.out:
        os.makedirs(a.out, exist_ok=True)
        with open(os.path.join(a.out, "regret.json"), "w") as f:
            json.dump(rows, f, indent=1)
        try:
            import matplotlib
            matplotlib.use("Agg")
            import matplotlib.pyplot as plt
            pts = [(float(b), r) for b, r in rows if b != "floor"]
            pts.sort()
            fig, ax = plt.subplots(1, 2, figsize=(9, 3.5))
            ax[0].plot([p[0] for p in pts], [p[1]["regret"] for p in pts], marker="o")
            ax[1].plot([p[0] for p in pts], [p[1]["gapW"] for p in pts], marker="o")
            floor = dict(rows).get("floor")
            if floor:
                ax[0].axhline(floor["regret"], ls="--", c="grey")
                ax[1].axhline(floor["gapW"], ls="--", c="grey")
            for x, t in zip(ax, ("regret vs gold (nats)", "gap-weighted agreement")):
                x.set_xscale("log"); x.set_xlabel("sims per decision"); x.set_title(t)
            fig.tight_layout()
            fig.savefig(os.path.join(a.out, "regret.png"), dpi=110)
        except ImportError:
            print("(matplotlib not available: no plot)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
