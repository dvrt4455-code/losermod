"""Human-likeness for the losermod trainer.

Every recording is measured the same way for the bot (b_) and the human opponent (h_): how fast and how jerkily the
camera turns, how far off the target the crosshair sits, how often it's still, the swing rhythm, and how often they
switch strafe direction. The bot's numbers are scored against what human players do (the middle of the humans'
spread over recent matches): 1 = right among them, near 0 = nothing like them. The judge uses this to refuse a new
version that wins more but looks clearly less human, human.txt explains it measure by measure, and the click rhythm
is nudged toward the humans' swing rhythm.
"""
import glob
import json
import os
import time

import numpy as np

HUMAN_TOL = 0.10       # a candidate may look at most this much less human than the kept setup (was 0.03: the user
                       # set the bar low on 21-12, it was refusing changes that won; settings.json "human_tol" overrides)
MIN_HUMAN = 15         # recordings per side needed before human-likeness counts in the judge
HUMAN_NAMES = {
    "yaw_q50": ("usual turn speed", "deg/tick"), "yaw_q90": ("fast turns", "deg/tick"),
    "yaw_q99": ("fastest flicks", "deg/tick"),
    "pitch_q50": ("usual up/down speed", "deg/tick"), "pitch_q90": ("fast up/down", "deg/tick"),
    "jerk_q50": ("turn smoothness (change of speed)", "deg/tick2"), "jerk_q90": ("sudden turn changes", "deg/tick2"),
    "err_q50": ("usual aim offset from target", "deg"), "err_q90": ("large aim offsets", "deg"),
    "still": ("share of ticks the camera is still", ""), "gap_mean": ("average gap between swings", "ticks"),
    "gap_cv": ("swing rhythm irregularity", ""), "long_gap": ("share of swing pauses", ""),
    "strafe_sw": ("strafe direction switches", "/s"),
}


def _wrapd(a):
    return (a + 180.0) % 360.0 - 180.0


def side_metrics(cols, me, other):
    seg = cols["_seg"]
    x, z, yaw, pitch = cols[me + "x"], cols[me + "z"], cols[me + "yaw"], cols[me + "pitch"]
    ox, oz = cols[other + "x"], cols[other + "z"]
    n = len(x)
    if n < 100:
        return None
    dist = np.hypot(ox - x, oz - z)
    cont = np.zeros(n, dtype=bool)
    cont[1:] = seg[1:] == seg[:-1]
    near = cont & (dist <= 6.0)
    near[1:] &= dist[:-1] <= 6.0
    if near.sum() < 100:
        return None
    dyaw_s = np.zeros(n)
    dyaw_s[1:] = _wrapd(yaw[1:] - yaw[:-1])
    dpit = np.zeros(n)
    dpit[1:] = pitch[1:] - pitch[:-1]
    dy = np.abs(dyaw_s[near])
    dp = np.abs(dpit[near])
    jm = near.copy()
    jm[1:] &= near[:-1]
    jm[0] = False
    jerk = np.abs(dyaw_s[1:] - dyaw_s[:-1])[jm[1:]]
    target = np.degrees(np.arctan2(oz - z, ox - x)) - 90.0
    err = np.abs(_wrapd(yaw - target))[near]
    m = {"yaw_q50": np.percentile(dy, 50), "yaw_q90": np.percentile(dy, 90), "yaw_q99": np.percentile(dy, 99),
         "pitch_q50": np.percentile(dp, 50), "pitch_q90": np.percentile(dp, 90),
         "err_q50": np.percentile(err, 50), "err_q90": np.percentile(err, 90),
         "still": float((dy < 0.1).mean())}
    if len(jerk) > 50:
        m["jerk_q50"] = np.percentile(jerk, 50)
        m["jerk_q90"] = np.percentile(jerk, 90)
    # swing rhythm in close range (what can be seen of it: an arm only restarts its swing every few ticks)
    sw = cols[me + "swing"] > 0.5
    idx = np.where(sw & (dist <= 4.0))[0]
    gaps = [b - a for a, b in zip(idx[:-1], idx[1:]) if seg[a] == seg[b] and b - a <= 12]
    if len(gaps) >= 10:
        g = np.array(gaps, dtype=float)
        m["gap_mean"] = g.mean()
        m["gap_cv"] = g.std() / (g.mean() + 1e-9)
        m["long_gap"] = float((g >= 6).mean())
    # strafe switches: own sideways movement relative to where it faces
    vx = np.zeros(n)
    vz = np.zeros(n)
    vx[1:] = x[1:] - x[:-1]
    vz[1:] = z[1:] - z[:-1]
    r = np.radians(yaw)
    lat = vx * -np.cos(r) + vz * -np.sin(r)
    sg = np.where(lat > 0.05, 1, np.where(lat < -0.05, -1, 0))[near & (dist <= 5.0)]
    sg = sg[sg != 0]
    if len(sg) > 40:
        m["strafe_sw"] = float((sg[1:] != sg[:-1]).sum()) / (len(sg) / 20.0)
    return {k: round(float(v), 4) for k, v in m.items()}


def _file_time(path):
    try:
        base = os.path.basename(path)[6:21]  # match-yyyyMMdd-HHmmss
        return int(time.mktime(time.strptime(base, "%Y%m%d-%H%M%S")))
    except ValueError:
        return int(os.path.getmtime(path))


def _file_tag(path):
    try:
        with open(path) as fh:
            first = fh.readline()
    except OSError:
        return None
    for part in first.split():
        if part.startswith("model="):
            m = part[6:]
            if m == "none":
                m = "a:none|m:none|r:none"
            if "|t:" not in m:
                m += "|t:none"
            if "|u:" not in m:
                m += "|u:none"
            return m
    return None


def update(here, rec, read_match):
    """Measures any recordings not measured yet (kept in humanness.json)."""
    path = os.path.join(here, "humanness.json")
    try:
        with open(path) as fh:
            hd = json.load(fh)
    except (OSError, ValueError):
        hd = {"files": {}}
    files = sorted(glob.glob(os.path.join(rec, "match-*.csv")))[-3000:]
    keep = {os.path.basename(f) for f in files}
    hd["files"] = {k: v for k, v in hd["files"].items() if k in keep}
    added = 0
    for f in files:
        b = os.path.basename(f)
        if b in hd["files"]:
            continue
        try:
            m = read_match(f)
        except OSError:
            continue
        added += 1
        if m is None:
            hd["files"][b] = {"t": _file_time(f), "tag": None, "b": None, "h": None}
            continue
        cols, _ = m
        hd["files"][b] = {"t": _file_time(f), "tag": _file_tag(f),
                          "b": side_metrics(cols, "b_", "h_"), "h": side_metrics(cols, "h_", "b_")}
    if added:
        tmp = path + ".tmp"
        with open(tmp, "w") as fh:
            json.dump(hd, fh)
        os.replace(tmp, path)
    return hd


def reference(hd):
    """What human players do: the middle and spread of each measure over the last 400 humans."""
    hs = [v["h"] for v in list(hd["files"].values())[-400:] if v.get("h")]
    ref = {}
    for k in HUMAN_NAMES:
        vals = np.array([h[k] for h in hs if k in h])
        if len(vals) < 20:
            continue
        med = float(np.median(vals))
        q1, q3 = np.percentile(vals, [25, 75])
        ref[k] = (med, max(float(q3 - q1) / 1.35, abs(med) * 0.1, 1e-3))
    return ref


def score(m, ref):
    if not m or not ref:
        return None
    sc = [np.exp(-0.5 * ((m[k] - med) / sd) ** 2) for k, (med, sd) in ref.items() if k in m]
    return float(np.mean(sc)) if len(sc) >= 5 else None


def scores_for(hd, ref, tg, since):
    out = []
    for v in hd["files"].values():
        if v.get("tag") == tg and v["t"] >= since:
            x = score(v["b"], ref)
            if x is not None:
                out.append(x)
    return out


def report(here, hd, ref):
    """human.txt: how human the bot looks, overall and measure by measure (furthest from humans first)."""
    recent = [v for v in list(hd["files"].values())[-200:] if v.get("b")]
    if len(recent) < 10 or not ref:
        return None
    bot_sc = [x for x in (score(v["b"], ref) for v in recent) if x is not None]
    hum_sc = [x for x in (score(v["h"], ref) for v in recent if v.get("h")) if x is not None]
    if not bot_sc:
        return None
    rows = []
    for k, (med, sd) in ref.items():
        vals = [v["b"][k] for v in recent if k in v["b"]]
        if len(vals) < 5:
            continue
        bm = float(np.median(vals))
        rows.append((abs(bm - med) / sd, k, bm, med))
    rows.sort(reverse=True)
    lines = [f"Human-likeness, last {len(recent)} matches (1.00 = right among human players)",
             f"  bot:    {np.mean(bot_sc):.2f}"]
    if hum_sc:
        lines.append(f"  humans: {np.mean(hum_sc):.2f}   (the players it fought, scored the same way)")
    lines += ["", "Measure by measure, furthest from humans first:"]
    for z, k, bm, med in rows:
        name, unit = HUMAN_NAMES[k]
        flag = "  <-- stands out" if z > 1.5 else ""
        lines.append(f"  {name:38s} bot {bm:8.3f}  humans {med:8.3f} {unit}{flag}")
    with open(os.path.join(here, "human.txt"), "w") as fh:
        fh.write("\n".join(lines) + "\n")
    return float(np.mean(bot_sc))


def calibrate_clicks(click, hd, log):
    """Learned click rhythm: nudges the clicker's irregularity and pauses toward what human swings look like. Only the
    rhythm: an arm visibly restarts its swing at most every few ticks, so the exact CPS can't be seen (that stays tuned
    for winning). Returns the updated settings, or None without enough data."""
    c = dict(click or {"spread": 0.16, "pause_p": 0.03})
    vals = list(hd["files"].values())[-300:]
    hum = [v["h"] for v in vals if v.get("h") and "gap_cv" in v["h"]]
    bot = [v["b"] for v in vals[-60:] if v.get("b") and "gap_cv" in v["b"]]
    if len(hum) < 30 or len(bot) < 20:
        return None
    h_cv = float(np.median([h["gap_cv"] for h in hum]))
    b_cv = float(np.median([b["gap_cv"] for b in bot]))
    h_lg = float(np.median([h["long_gap"] for h in hum]))
    b_lg = float(np.median([b["long_gap"] for b in bot]))
    old = dict(c)
    c["spread"] = round(float(np.clip(c["spread"] * np.clip(np.sqrt(h_cv / max(b_cv, 1e-3)), 0.85, 1.18), 0.06, 0.35)), 4)
    c["pause_p"] = round(float(np.clip(c["pause_p"] + 0.3 * (h_lg - b_lg), 0.0, 0.15)), 4)
    if c != old:
        log(f"click rhythm toward humans: spread {old['spread']}->{c['spread']}, pauses {old['pause_p']}->{c['pause_p']} "
            f"(swing irregularity bot {b_cv:.2f} vs humans {h_cv:.2f}, pauses {b_lg:.2f} vs {h_lg:.2f})")
    return c
