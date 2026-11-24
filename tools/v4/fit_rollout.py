"""Fit v4's rollout stand-in (docs/v4-design.md §6.1): multinomial logistic regression on v4's decisions.

Reads the replay's REPLAY_V4FEAT rows (feat-*.jsonl: per CAT ship-snapshot, the RolloutFeatures at t = 0, the target
candidates, the options, v4's label y4 and the reference search's label yR), fits with Newton's method and an L2
penalty (numpy only), reports held-out accuracy and log-loss against the majority class and the hand rules, and writes
the JSON that plan2 RolloutModel.load reads.

  python tools/v4/fit_rollout.py OUT.json DIR [DIR ...] [--labels ref|v4|both] [--holdout 4,8] [--l2 1.0] [--inter]

Hold-out: whole seeds (by the seed number in the file name, every capture). The exported model is refitted on all rows.
"""
import argparse
import glob
import json
import math
import os
import re

import numpy as np

BASE = ["flux", "hard", "hull", "armor", "ovl", "vent", "shield", "canVent", "inRate", "threat", "support",
        "hasTgt", "gap", "closing", "tFlux", "tHull", "tDown", "sysReady", "sHold", "sBack", "since"]
CAND = ["gap", "flux", "hull", "down", "cur", "near", "danger"]
IX = {n: i for i, n in enumerate(BASE)}
# a few interaction terms (--inter): the underfit check, not exported
INTER = [("flux", "threat"), ("hull", "threat"), ("inRate", "threat"), ("sBack", "flux"), ("sBack", "inRate"),
         ("hard", "inRate"), ("gap", "threat"), ("since", "sBack")]


def load(dirs):
    rows = []
    for d in dirs:
        for f in sorted(glob.glob(os.path.join(d, "feat-*.jsonl"))):
            seed = int(re.search(r"seed(\d+)", os.path.basename(f)).group(1))
            src = os.path.basename(f).split("-")[1]
            for line in open(f):
                o = json.loads(line)
                o["seed"] = seed
                o["src"] = src
                rows.append(o)
    return rows


def label(o, which):
    if which == "cold":
        return o.get("yC")
    if which == "ref":
        return o["yR"]
    if which == "v4":
        return o["y4"]
    return o["yR"] if o["yR"] is not None else o["y4"]


def softmax_rows(z, mask):
    z = np.where(mask, z, -1e30)
    z = z - z.max(axis=1, keepdims=True)
    e = np.exp(z) * mask
    return e / e.sum(axis=1, keepdims=True)


def fit_softmax(X, y, mask, l2, iters=30, wt=None):
    """Masked multinomial logistic regression by Newton's method (row weights [wt]). X has a bias column; the bias isn't penalized."""
    n, f = X.shape
    wt = np.ones(n) if wt is None else wt
    c = mask.shape[1]
    W = np.zeros((c, f))
    pen = np.full(f, l2)
    pen[-1] = 1e-6
    for _ in range(iters):
        P = softmax_rows(X @ W.T, mask)
        Y = np.zeros_like(P)
        Y[np.arange(n), y] = 1.0
        G = (((P - Y) * wt[:, None]).T @ X) + W * pen
        H = np.zeros((c * f, c * f))
        for a in range(c):
            for b in range(c):
                w = wt * P[:, a] * ((1.0 if a == b else 0.0) - P[:, b])
                H[a * f:(a + 1) * f, b * f:(b + 1) * f] = (X * w[:, None]).T @ X
        H += np.diag(np.tile(pen, c)) + 1e-8 * np.eye(c * f)
        step = np.linalg.lstsq(H, G.reshape(-1), rcond=None)[0].reshape(c, f)
        W -= step
        if np.abs(step).max() < 1e-6:
            break
    return W


def fit_clogit(groups, l2, iters=30):
    """Conditional logit: each group is (candidate matrix, chosen index)."""
    f = groups[0][0].shape[1]
    w = np.zeros(f)
    for _ in range(iters):
        g = l2 * w
        H = l2 * np.eye(f)
        for C, k in groups:
            z = C @ w
            p = np.exp(z - z.max())
            p /= p.sum()
            m = p @ C
            g += m - C[k]
            H += (C * p[:, None]).T @ C - np.outer(m, m)
        step = np.linalg.solve(H + 1e-8 * np.eye(f), g)
        w -= step
        if np.abs(step).max() < 1e-6:
            break
    return w


def design(rows, inter):
    X = np.array([o["x"] for o in rows], dtype=float)
    if inter:
        X = np.hstack([X] + [(X[:, IX[a]] * X[:, IX[b]])[:, None] for a, b in INTER])
    return X


def standardize(X, mean=None, std=None):
    if mean is None:
        mean = X.mean(axis=0)
        std = X.std(axis=0)
        std = np.where(std < 1e-9, 1.0, std)
    return (X - mean) / std, mean, std


def with_bias(Z):
    return np.hstack([Z, np.ones((Z.shape[0], 1))])


def masks(rows, part):
    if part == "stance":
        return np.array([[1, o["m"][3] == 1 or (label_cache[id(o)][0] == 1), 1] for o in rows], dtype=bool)
    return np.array([[1, o["m"][0] == 1 or label_cache[id(o)][1] == 1, o["m"][1] == 1 or label_cache[id(o)][1] == 2]
                     for o in rows], dtype=bool)


label_cache = {}
CHANGE_W = 1.0


def hand(o):
    """The hand rules (the coordinator's first spec), on the raw features: stance, flux, sys, target index."""
    x = dict(zip(BASE, o["x"]))
    rate = (math.exp(x["inRate"]) - 1.0) / 10.0
    threat = math.exp(x["threat"]) - 1.0
    prev = 2 if x["sBack"] > 0.5 else 1 if x["sHold"] > 0.5 else 0
    danger = x["flux"] + 2.0 * rate
    if x["ovl"] > 0.5 or danger > 0.9 or (x["hull"] < 0.35 and threat > 0.5):
        st = 2
    elif prev == 2 and x["flux"] < 0.4 and rate < 0.02:
        st = 0
    else:
        st = prev
    if o["m"][1] and x["flux"] > 0.5 and threat < 0.05:
        fl = 2
    elif o["m"][0] and x["hard"] > 0.3 and rate < 0.01:
        fl = 1
    else:
        fl = 0
    cands = o["c"]
    cur = next((i for i, c in enumerate(cands) if c[4] > 0.5), None)
    near = next((i for i, c in enumerate(cands) if c[5] > 0.5), 0)
    return st, fl, 0, cur if cur is not None else near


def metrics(P, y):
    acc = float((P.argmax(axis=1) == y).mean())
    ll = float(-np.log(np.clip(P[np.arange(len(y)), y], 1e-12, 1)).mean())
    return acc, ll


def hard_probs(pred, mask, eps=0.05):
    P = np.where(mask, eps, 0.0)
    P[np.arange(len(pred)), pred] = 1.0
    return P / P.sum(axis=1, keepdims=True)


def run_part(train, test, part, col, l2, inter):
    tr = [o for o in train if label_cache[id(o)] is not None]
    te = [o for o in test if label_cache[id(o)] is not None]
    if part == "sys":
        tr = [o for o in tr if o["m"][2] == 1]
        te = [o for o in te if o["m"][2] == 1]
    if not tr:
        return None
    Xtr, mean, std = standardize(design(tr, inter))
    Xte = standardize(design(te, inter), mean, std)[0] if te else None
    ytr = np.array([label_cache[id(o)][col] for o in tr])
    yte = np.array([label_cache[id(o)][col] for o in te]) if te else None
    if part == "sys":
        mtr = np.ones((len(tr), 2), dtype=bool)
        mte = np.ones((len(te), 2), dtype=bool)
    else:
        mtr, mte = masks(tr, part), masks(te, part)
    wt = None
    if part == "stance" and CHANGE_W != 1.0:
        prev = np.array([2 if o["x"][IX["sBack"]] > 0.5 else 1 if o["x"][IX["sHold"]] > 0.5 else 0 for o in tr])
        wt = np.where(prev != ytr, CHANGE_W, 1.0)
    W = fit_softmax(with_bias(Xtr), ytr, mtr, l2, wt=wt)
    out = {"W": W, "mean": mean, "std": std, "n": (len(tr), len(te))}
    if te:
        P = softmax_rows(with_bias(Xte) @ W.T, mte)
        out["model"] = metrics(P, yte)
        freq = np.bincount(ytr, minlength=mtr.shape[1]) + 1.0
        Pm = np.where(mte, freq, 0.0)
        Pm /= Pm.sum(axis=1, keepdims=True)
        out["majority"] = metrics(Pm, yte)
        k = {"stance": 0, "flux": 1, "sys": 2}[part]
        hp = np.array([hand(o)[k] for o in te])
        out["hand"] = metrics(hard_probs(hp, mte), yte)
        if part == "stance":
            keep = np.array([2 if o["x"][IX["sBack"]] > 0.5 else 1 if o["x"][IX["sHold"]] > 0.5 else 0 for o in te])
            out["keep"] = metrics(hard_probs(keep, mte), yte)
            # the change rows (label stance != the previous stance): how often they happen, how often the model's
            # argmax changes, and its hit rate on them (a stand-in that never changes scores 0 there)
            ch = keep != yte
            pc = P.argmax(axis=1) != keep
            out["change"] = (float(ch.mean()), float(pc.mean()), float((P.argmax(axis=1) == yte)[ch].mean()) if ch.any() else 0.0,
                             float((P.argmax(axis=1) == yte)[pc].mean()) if pc.any() else 0.0)
        out["classes"] = np.bincount(yte, minlength=mtr.shape[1]).tolist()
    return out


def cand_groups(rows, mean=None, std=None):
    gs = []
    for o in rows:
        lab = label_cache[id(o)]
        if lab is None or lab[3] < 0 or len(o["c"]) < 2:
            continue
        C = np.array(o["c"], dtype=float)
        gs.append((C, lab[3]))
    if not gs:
        return [], mean, std
    if mean is None:
        allc = np.vstack([g[0] for g in gs])
        mean = allc.mean(axis=0)
        std = allc.std(axis=0)
        std = np.where(std < 1e-9, 1.0, std)
    return [((C - mean) / std, k) for C, k in gs], mean, std


def run_target(train, test, l2):
    gtr, mean, std = cand_groups(train)
    if not gtr:
        return None
    w = fit_clogit(gtr, l2)
    out = {"w": w, "mean": mean, "std": std}
    gte = cand_groups(test, mean, std)[0]
    if gte:
        acc = ll = accm = llm = acch = llh = 0.0
        te = [o for o in test if label_cache[id(o)] is not None and label_cache[id(o)][3] >= 0 and len(o["c"]) >= 2]
        for (C, k), o in zip(gte, te):
            z = C @ w
            p = np.exp(z - z.max())
            p /= p.sum()
            acc += p.argmax() == k
            ll -= math.log(max(1e-12, p[k]))
            # majority: keep the current target (else the nearest)
            cur = next((i for i, c in enumerate(o["c"]) if c[4] > 0.5), None)
            base = cur if cur is not None else next((i for i, c in enumerate(o["c"]) if c[5] > 0.5), 0)
            pm = np.full(len(C), 0.05 / max(1, len(C) - 1))
            pm[base] = 0.95
            accm += base == k
            llm -= math.log(pm[k])
            hp = hand(o)[3]
            acch += hp == k
            ph = np.full(len(C), 0.05 / max(1, len(C) - 1))
            ph[hp] = 0.95
            llh -= math.log(ph[k])
        n = len(gte)
        out["model"] = (acc / n, ll / n)
        out["majority"] = (accm / n, llm / n)
        out["hand"] = (acch / n, llh / n)
        out["n"] = (len(gtr), n)
    return out


def fit_all(train, test, l2, inter):
    res = {}
    for part, col in (("stance", 0), ("flux", 1), ("sys", 2)):
        res[part] = run_part(train, test, part, col, l2, inter)
    res["target"] = run_target(train, test, l2)
    return res


def report(res, title):
    print("== " + title)
    for part, r in res.items():
        if r is None or "model" not in r:
            print("  %-6s (no held-out rows)" % part)
            continue
        print("  %-6s n train/test %s  held-out acc / log-loss: model %.3f / %.3f  majority %.3f / %.3f  hand %.3f / %.3f%s" % (
            part, r["n"], r["model"][0], r["model"][1], r["majority"][0], r["majority"][1], r["hand"][0], r["hand"][1],
            ("  classes " + str(r["classes"])) if "classes" in r else "") +
            ("  keep-previous %.3f / %.3f" % r["keep"] if "keep" in r else ""))
        if "change" in r:
            print("         changes: label %.3f  predicted %.3f  hit on label changes %.3f  precision of predicted changes %.3f" % r["change"])


def export(res, path, name):
    st, fl, sy, tg = res["stance"], res["flux"], res["sys"], res["target"]
    f = len(BASE)
    out = {"name": name, "base": BASE, "cand": CAND, "mean": st["mean"].tolist(), "std": st["std"].tolist()}

    # every part was standardized on its own rows: re-express each in the stance part's standardization
    def restd(r):
        W = r["W"]
        Wf, b = W[:, :f], W[:, f]
        raw = Wf / r["std"]
        braw = b - (Wf * r["mean"] / r["std"]).sum(axis=1)
        Wn = raw * st["std"]
        bn = braw + (raw * st["mean"]).sum(axis=1)
        return Wn, bn
    sw, sb = restd(st)
    fw, fb = restd(fl)
    out.update(stanceW=sw.tolist(), stanceB=sb.tolist(), fluxW=fw.tolist(), fluxB=fb.tolist())
    if sy is not None:
        yw, yb = restd(sy)
        out.update(sysW=(yw[1] - yw[0]).tolist(), sysB=float(yb[1] - yb[0]))
    else:
        out.update(sysW=[0.0] * f, sysB=-1.0)
    out.update(cMean=tg["mean"].tolist(), cStd=tg["std"].tolist(), candW=tg["w"].tolist())
    json.dump(out, open(path, "w"), indent=1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("out")
    ap.add_argument("dirs", nargs="+")
    ap.add_argument("--labels", default="both")
    ap.add_argument("--holdout", default="4,8")
    ap.add_argument("--l2", type=float, default=1.0)
    ap.add_argument("--inter", action="store_true")
    ap.add_argument("--change-weight", type=float, default=1.0, help="weight of stance rows whose label differs from the previous stance")
    a = ap.parse_args()
    global CHANGE_W
    CHANGE_W = a.change_weight
    rows = load(a.dirs)
    for o in rows:
        label_cache[id(o)] = label(o, a.labels)
    hold = {int(x) for x in a.holdout.split(",")}
    train = [o for o in rows if o["seed"] not in hold]
    test = [o for o in rows if o["seed"] in hold]
    n_lab = sum(1 for o in rows if label_cache[id(o)] is not None)
    print("rows %d (labelled %d, labels %s); train seeds %s, held-out %s" % (len(rows), n_lab, a.labels,
          sorted({o["seed"] for o in train}), sorted(hold)))
    res = fit_all(train, test, a.l2, False)
    report(res, "linear, held-out seeds")
    if a.inter:
        report(fit_all(train, test, a.l2, True), "with %d interaction terms (underfit check)" % len(INTER))
    full = fit_all(rows, [], a.l2, False)
    export(full, a.out, os.path.basename(a.out))
    print("wrote " + a.out)


if __name__ == "__main__":
    main()
