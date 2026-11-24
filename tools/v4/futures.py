"""v4's learned terminal value (docs/v4-design.md §7): pair real states with what really happened after them, fit V.

Input: per capture seed, the replay's REPLAY_V4STATE dump (model v4-state: per snapshot and side, plan2
TerminalFeatures with that side as "own", and each ship's owner, worth and max hull) and the trace folder it came from.
The outcome after a state at time t, for the "own" side, over (t, t + H]: what the enemy lost (armor + hull, plus its
worth on a death) less what we lost (armor x armorCost + hull x hullCost + worth x deathCost on a death), each event
discounted by exp(-(te - t) / tau): the net value's units (Judge.net; Tuning armorCost 1, hullCost 4, deathCost 3).
A death is a ship whose records end inside the window under half its max hull (docs/v3-design.md §14).

  python tools/v4/futures.py OUT.json STATES_DIR [--h 60] [--tau 20] [--holdout 4,8] [--l2 1.0]

STATES_DIR holds state-<capture>-seed<N>.jsonl files and a folders.txt mapping each file to its trace folder.
Fits ridge regression of Y_H (thousands) on standardized features; reports held-out RMSE and R^2 against the train
mean and the hand-weighted terminal term; writes the JSON that plan2 TerminalModel.load reads.
"""
import argparse
import glob
import json
import math
import os
import re

import numpy as np

ARMOR_COST, HULL_COST, DEATH_COST = 1.0, 4.0, 3.0


def load_trace(folder):
    hp = {}
    dmg = {}
    tmax = 0.0
    for p in sorted(glob.glob(os.path.join(folder, "part_*.data"))):
        for line in open(p, encoding="utf-8"):
            if line.startswith('{"k":"ship"'):
                o = json.loads(line)
                hp.setdefault(o["id"], []).append((o["t"], o.get("hp", 0.0)))
                tmax = max(tmax, o["t"])
            elif line.startswith('{"k":"dmg"'):
                o = json.loads(line)
                dmg.setdefault(o["tgt"], []).append((o["t"], o.get("hl", 0.0), o.get("ar", 0.0)))
    return hp, dmg, tmax


def outcome(row, hp, dmg, tmax, h, tau):
    """Own-side net value over (t, t + h], discounted; and the undiscounted one."""
    t = row["t"]
    own = row["own"]
    disc = undisc = 0.0
    for sid, (owner, worth, max_hull) in row["ships"].items():
        sign = -1.0 if owner == own else 1.0
        a_cost = ARMOR_COST if owner == own else 1.0
        h_cost = HULL_COST if owner == own else 1.0
        for (te, hl, ar) in dmg.get(sid, ()):
            if t < te <= t + h:
                v = a_cost * ar + h_cost * hl
                disc += sign * v * math.exp(-(te - t) / tau)
                undisc += sign * v
        recs = hp.get(sid)
        if recs:
            te, last_hp = recs[-1]
            if t < te <= t + h and te < tmax - 0.5 and last_hp < 0.5 * max_hull:
                v = (DEATH_COST if owner == own else 1.0) * worth
                disc += sign * v * math.exp(-(te - t) / tau)
                undisc += sign * v
    return disc / 1000.0, undisc / 1000.0


def hand(x, names):
    """The hand-weighted terminal term: hull, flux headroom and exposure, own less enemy (worth-weighted, thousands)."""
    f = dict(zip(names, x))
    side = lambda p: f[p + "hull"] - 0.5 * f[p + "flux"] - 0.5 * f[p + "exposed"] - 0.5 * f[p + "down"]
    return side("own_") - side("en_")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("states")
    ap.add_argument("--h", type=float, default=60.0)
    ap.add_argument("--tau", type=float, default=20.0)
    ap.add_argument("--holdout", default="4,8")
    ap.add_argument("--l2", type=float, default=1.0)
    a = ap.parse_args()
    folders = dict(line.split("\t") for line in open(os.path.join(a.states, "folders.txt")).read().splitlines() if line)
    rows = []
    names = None
    for f in sorted(glob.glob(os.path.join(a.states, "state-*.jsonl"))):
        base = os.path.basename(f)
        seed = int(re.search(r"seed(\d+)", base).group(1))
        cap = base.split("-")[1]
        hp, dmg, tmax = load_trace(folders[base].strip())
        for line in open(f):
            o = json.loads(line)
            # CAT runs: only the CAT side as own (the other side is vanilla's, whose future CAT doesn't play)
            if o["cat"] >= 0 and o["own"] != o["cat"]:
                continue
            for hh in (20.0, 40.0, a.h):
                o["y%d" % hh] = outcome(o, hp, dmg, tmax, hh, a.tau)
            o["seed"] = seed
            o["cap"] = cap
            rows.append(o)
    from_names = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "terminal_names.json")))
    names = from_names
    hold = {int(x) for x in a.holdout.split(",")}
    tr = [o for o in rows if o["seed"] not in hold]
    te = [o for o in rows if o["seed"] in hold]
    print("states %d (train %d, held-out %d; seeds held out %s); captures %s" % (len(rows), len(tr), len(te), sorted(hold),
          sorted({o["cap"] for o in rows})))

    def xy(rs, key, disc=0):
        return np.array([r["x"] for r in rs]), np.array([r[key][disc] for r in rs])

    def fit(X, y, l2):
        m = X.mean(axis=0)
        s = X.std(axis=0)
        s = np.where(s < 1e-9, 1.0, s)
        Z = np.hstack([(X - m) / s, np.ones((len(X), 1))])
        P = l2 * np.eye(Z.shape[1])
        P[-1, -1] = 1e-9
        w = np.linalg.solve(Z.T @ Z + P, Z.T @ y)
        return m, s, w

    def pred(X, m, s, w):
        return np.hstack([(X - m) / s, np.ones((len(X), 1))]) @ w

    def score(y, p):
        r = y - p
        return math.sqrt(float((r ** 2).mean())), 1.0 - float((r ** 2).sum() / max(1e-12, ((y - y.mean()) ** 2).sum()))

    for key in ("y20", "y40", "y%d" % a.h):
        for disc, label in ((0, "discounted tau %.0f s" % a.tau), (1, "undiscounted")):
            Xtr, ytr = xy(tr, key, disc)
            Xte, yte = xy(te, key, disc)
            m, s, w = fit(Xtr, ytr, a.l2)
            mod = score(yte, pred(Xte, m, s, w))
            base = score(yte, np.full_like(yte, ytr.mean()))
            htr = np.array([hand(x, names) for x in Xtr])
            hte = np.array([hand(x, names) for x in Xte])
            k = float(np.dot(htr - htr.mean(), ytr - ytr.mean()) / max(1e-12, ((htr - htr.mean()) ** 2).sum()))
            hs = score(yte, ytr.mean() + k * (hte - htr.mean()))
            print("  %-4s %-22s held-out RMSE (thousands) / R^2: learned %.2f / %.3f  train mean %.2f / %.3f  "
                  "hand (scale fitted) %.2f / %.3f  [y mean %.2f sd %.2f]" % (key, label, mod[0], mod[1], base[0], base[1],
                                                                              hs[0], hs[1], yte.mean(), yte.std()))
    # export: fitted on every state, the primary target (discounted, horizon h)
    X, y = xy(rows, "y%d" % a.h, 0)
    m, s, w = fit(X, y, a.l2)
    json.dump({"names": names, "mean": m.tolist(), "std": s.tolist(), "w": w[:-1].tolist(), "b": float(w[-1]),
               "scale": 1000.0, "h": a.h, "tau": a.tau, "n": len(rows)}, open(a.out, "w"), indent=1)
    print("weights (standardized): " + ", ".join("%s %+.2f" % (n, v) for n, v in zip(names, w[:-1])))
    print("wrote " + a.out)


if __name__ == "__main__":
    main()
