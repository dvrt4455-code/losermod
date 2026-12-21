"""
losermod trainer: learns from the real players the bot fights, and keeps what it learned only when the bot does at
least as well with it as without.

Three parts, each learned from the opponents (real players) in the recorded matches:
  aim   how humans turn the camera in melee
  move  how they move in a fight: forward / back, strafing, jumping, sprinting (spacing, pushing in, backing off)
  rod   when they cast a rod, and how far they lead / how high they aim (from casts that hooked)
All three see the same situation: distance, height, both players' movement, health, items, rods, hits and swings,
the last 2 seconds of the fight (strafe switches, hits each way, closing speed) and the duel mode.

By default it only learns from players who BEAT the bot (settings.json: "learn_from": "winners"; "all" = everyone).

Runs on its own next to Minecraft (the mod starts it, or run start_trainer.bat). Every 30 s it:
  1. checks the part being tested: the mod picks the kept setup or the new one at random for each match, so both
     meet the same kind of opponents at the same times; after enough games it keeps the better one;
  2. when nothing is being tested and enough new matches came in, trains the next part (aim, move, rod in turn)
     on everything recorded so far and hands it to the mod to test (active.json).

Files (all in this folder):
  recordings/match-*.csv   one per match, written by the mod
  results.csv              one line per match: which parts were used, won, hits landed / taken
  models/*.json            the trained parts
  active.json              which parts the mod uses ({"aim": "aim-v3", "move": "none", "rod": "none"})
  state.json               the trainer's bookkeeping (kept parts, part being tested, history)
  status.txt               what the trainer is doing, in plain words
"""
import glob
import json
import os
import random
import socket
import sys
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import humanness as hn_  # noqa: E402
REC = os.path.join(HERE, "recordings")
MODELS = os.path.join(HERE, "models")
STATE = os.path.join(HERE, "state.json")
ACTIVE = os.path.join(HERE, "active.json")
RESULTS = os.path.join(HERE, "results.csv")
STATUS = os.path.join(HERE, "status.txt")
SETTINGS = os.path.join(HERE, "settings.json")

FIRST_MODEL_MATCHES = 30      # matches recorded before the first model
RETRAIN_EVERY = 25            # new matches before training again
TEST_GAMES = 40               # games a new part plays before it's judged
# A test used to get only ~23% of the games (25% hand-written yardstick, 30% exploring, the rest split in half), so
# 40 test games took ~170 games (20-12-19). Now: smaller yardstick and exploring shares, and the test gets 60% of the
# rest - 40 test games in ~95.
EARLY_GAMES = 20
EARLY_DROP_Z = -2.0
EARLY_KEEP_Z = 2.3   # a clear winner is judged early too (a stricter bar than at 40 games: fewer games, more luck)
CONTROL_SHARE = 0.15          # share of matches always played fully hand-written, as the fixed yardstick
KEEP_Z = 1.0                  # a new part must beat the kept setup by at least this many standard errors (about 84% sure)
DRIFT_GAMES = 80              # kept-setup games compared with the hand-written yardstick
DRIFT_Z = -1.5                # kept setup this far below the yardstick: back to hand-written
JUDGE_VERSION = 2
MIN_ROWS = 8000               # usable ticks needed to train aim / move
MIN_CASTS = 40                # rod casts needed to learn when to rod
MIN_HIT_CASTS = 60            # rod casts that hooked, needed to learn rod aim
PARTS = ["aim", "move", "rod", "tac", "tune"]
# no sword-aim model any more (copying human camera moves doesn't win fights; the rod aim corrects itself every cast):
# the test games go to the tactics and the tuning
TRAIN_PARTS = ["tac", "tune", "tac", "tune"]
# Settings work together: half the tuning tries change a whole group of settings at once (each a step up or down),
# judged together, so combinations that only work together can be found - not only one setting at a time.
JOINT_SHARE = 0.5
FORCED_TESTS = [("anti-combo off", {"cbreak": 0, "jump_reset_jitter": 1, "escape_commit": 1}),
                ("original approach", {"orig_approach": 1})]
JOINT_KEYS = (5, 12)  # in turn (move / rod nets are superseded by the tactics)
HIST = 41                     # ticks of history the features look at (2 s)
N_FEATURES = 37
MODES = ["Classic", "OP", "Combo", "Boxing", "Sumo"]
ROD_AIM_IDX = [2, 3, 4, 5, 6, 7, 8, 13, 14, 25, 30, 32, 33, 34, 35, 36]
SNAP_COLS = ["x", "y", "z", "yaw", "pitch", "ground", "hurt", "swing", "hp", "item", "hook"]
DEFAULTS = {"hp": 20.0, "item": 1.0, "hook": 0.0, "swing": 0.0, "sprint": 0.0, "use": 0.0}


def log(msg):
    print(time.strftime("%H:%M:%S ") + msg, flush=True)


def status(msg):
    try:
        with open(STATUS, "w") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S\n") + msg + "\n")
    except OSError:
        pass


# ---------------------------------------------------------------- features (keep identical to Learn.kt)
def wrap(a):
    v = np.mod(np.asarray(a, dtype=np.float64), 360.0)
    return np.where(v >= 180.0, v - 360.0, v)


def features(s, t, mode):
    """s, t: dicts of arrays shaped (n, 41): [:, 0] = now, [:, 1] = a tick ago ... (subject s, the one they fight t).
    mode: (n,) duel mode index (-1 = unknown). Returns (n, 37)."""
    n = s["x"].shape[0]
    f = np.zeros((n, N_FEATURES))
    ex, ey, ez = s["x"][:, 0], s["y"][:, 0] + 1.62, s["z"][:, 0]
    dx, dz = t["x"][:, 0] - ex, t["z"][:, 0] - ez
    dy = t["y"][:, 0] + 1.2 - ey
    h = np.maximum(np.sqrt(dx * dx + dz * dz), 1e-6)
    yaw_to = np.degrees(np.arctan2(dz, dx)) - 90.0
    pitch_to = -np.degrees(np.arctan2(dy, h))
    f[:, 0] = wrap(yaw_to - s["yaw"][:, 0]) / 30.0
    f[:, 1] = (pitch_to - s["pitch"][:, 0]) / 30.0
    f[:, 2] = h / 6.0
    f[:, 3] = (t["y"][:, 0] - s["y"][:, 0]) / 2.0
    yr = np.radians(s["yaw"][:, 0])
    fx, fz = -np.sin(yr), np.cos(yr)
    svx, svz = s["x"][:, 0] - s["x"][:, 1], s["z"][:, 0] - s["z"][:, 1]
    f[:, 4] = (svx * fx + svz * fz) * 5.0
    f[:, 5] = (svx * fz - svz * fx) * 5.0
    rx, rz = dx / h, dz / h
    tvx, tvz = t["x"][:, 0] - t["x"][:, 1], t["z"][:, 0] - t["z"][:, 1]
    f[:, 6] = (tvx * rx + tvz * rz) * 5.0
    f[:, 7] = (-tvx * rz + tvz * rx) * 5.0
    f[:, 8] = (-svx * rz + svz * rx) * 5.0
    f[:, 9] = wrap(s["yaw"][:, 0] - s["yaw"][:, 2]) / 2.0 / 10.0
    f[:, 10] = (s["pitch"][:, 0] - s["pitch"][:, 2]) / 2.0 / 10.0
    f[:, 11] = wrap(s["yaw"][:, 2] - s["yaw"][:, 4]) / 2.0 / 10.0
    f[:, 12] = (s["pitch"][:, 2] - s["pitch"][:, 4]) / 2.0 / 10.0
    f[:, 13] = s["ground"][:, 0]
    f[:, 14] = t["ground"][:, 0]
    f[:, 15] = s["hurt"][:, 0] / 10.0
    f[:, 16] = t["hurt"][:, 0] / 10.0
    sw = s["swing"][:, :21] > 0.5
    since = np.where(sw.any(1), sw.argmax(1), 20)
    f[:, 17] = since / 20.0
    f[:, 18] = s["hp"][:, 0] / 20.0
    f[:, 19] = t["hp"][:, 0] / 20.0
    f[:, 20] = (s["item"][:, 0] == 1)
    f[:, 21] = (s["item"][:, 0] == 2)
    f[:, 22] = (t["item"][:, 0] == 2) | (t["item"][:, 0] == 3)
    f[:, 23] = (t["hook"][:, 0] == 3)
    f[:, 24] = (s["hook"][:, 0] > 0)
    # the last 2 seconds
    tang = -(t["x"][:, :40] - t["x"][:, 1:41]) * rz[:, None] + (t["z"][:, :40] - t["z"][:, 1:41]) * rx[:, None]
    f[:, 25] = tang[:, :20].mean(1) * 5.0
    sg = np.where(tang > 0.03, 1, np.where(tang < -0.03, -1, 0))
    f[:, 26] = (sg[:, :39] * sg[:, 1:40] == -1).sum(1) / 5.0
    f[:, 27] = (t["hurt"][:, :40] > t["hurt"][:, 1:41]).sum(1) / 5.0
    f[:, 28] = (s["hurt"][:, :40] > s["hurt"][:, 1:41]).sum(1) / 5.0
    f[:, 29] = np.abs(wrap(s["yaw"][:, :20] - s["yaw"][:, 1:21])).mean(1) / 10.0
    d20 = np.sqrt((t["x"][:, 20] - s["x"][:, 20]) ** 2 + (t["z"][:, 20] - s["z"][:, 20]) ** 2)
    f[:, 30] = (h - d20) / 4.0
    cast = (s["hook"][:, :40] > 0) & (s["hook"][:, 1:41] == 0)
    f[:, 31] = np.where(cast.any(1), cast.argmax(1), 40) / 40.0
    for i in range(5):
        f[:, 32 + i] = (mode == i)
    return f


# ---------------------------------------------------------------- reading the recordings
def read_match(path):
    rows, result, header, mode, version = [], None, None, -1, 1
    with open(path) as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            if line.startswith("#result,"):
                result = line.split(",", 1)[1]
                continue
            if line.startswith("#"):
                parts = line.split()
                for i, part in enumerate(parts):
                    if part.startswith("bot=") and part[4:] in MODES:
                        mode = MODES.index(part[4:])
                    if part == "losermod-learn" and i + 1 < len(parts) and parts[i + 1].startswith("v"):
                        try:
                            version = int(parts[i + 1][1:])
                        except ValueError:
                            pass
                continue
            if line.startswith("tick,"):
                header = line.split(",")
                continue
            try:
                rows.append([float(v) for v in line.split(",")])
            except ValueError:
                pass
    if header is None:
        return None
    a = np.array([r for r in rows if len(r) == len(header)])
    if len(a) < 60:
        return None
    cols = {name: a[:, i] for i, name in enumerate(header)}
    for p in ("h_", "b_"):  # older recordings: no items / health / hooks
        for c, v in DEFAULTS.items():
            cols.setdefault(p + c, np.full(len(a), v))
    tick = cols["tick"]
    seg = np.zeros(len(a), dtype=int)
    for i in range(1, len(a)):
        seg[i] = seg[i - 1] if tick[i] - tick[i - 1] == 1 else i
    cols["_seg"] = seg
    cols["_mode"] = mode
    cols["_version"] = version
    return cols, result


def windows(cols, idx, prefix, back, snap_cols=None):
    seg = cols["_seg"][idx]
    I = np.maximum(idx[:, None] - back - np.arange(HIST)[None, :], seg[:, None])
    return {c: cols[prefix + c][I] for c in (snap_cols or SNAP_COLS)}


def match_rows(cols, delay):
    """Rows (ticks) of one match where the human (h_*) is the subject, the bot (b_*) the target as the human saw it
    `delay` ticks ago, with 2 ticks of future in the same unbroken stretch."""
    n = len(cols["tick"])
    seg = cols["_seg"]
    idx = np.arange(0, n - 2)
    idx = idx[(seg[idx + 2] == seg[idx]) & (idx - delay >= seg[idx])]
    return idx


def match_weights(cols, result, idx):
    base = {"human": 1.5, "bot": 0.7}.get(result, 1.0)
    dist = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
    rise_b = np.r_[0, (np.diff(cols["b_hurt"]) > 0) & (dist[1:] < 6)].astype(float)  # the human landed a hit
    rise_h = np.r_[0, (np.diff(cols["h_hurt"]) > 0) & (dist[1:] < 6)].astype(float)  # the human got hit
    k = np.ones(81)
    trade = np.convolve(rise_b, k, "same") - np.convolve(rise_h, k, "same")
    return base * np.exp(0.25 * np.clip(trade[idx], -4, 4))


def human_tol():
    """settings.json "human_tol": how much less human-looking a winning change may be and still be kept."""
    try:
        with open(os.path.join(HERE, "settings.json")) as fh:
            return float(json.load(fh).get("human_tol", hn_.HUMAN_TOL))
    except Exception:
        return hn_.HUMAN_TOL


def explore_share():
    """settings.json "explore_share": the share of matches where the tactics try options out (to learn what works)."""
    try:
        with open(SETTINGS) as fh:
            return min(float(json.load(fh).get("explore_share", 0.15)), 0.15)
    except (OSError, ValueError):
        return 0.3


def learn_from():
    """settings.json: "learn_from": "winners" (only players who beat the bot - the default) or "all"."""
    try:
        with open(SETTINGS) as fh:
            return json.load(fh).get("learn_from", "winners")
    except (OSError, ValueError):
        return "winners"


def build(matches, part, delay):
    """Per match: features, labels, weights, and the raw windows (for the mod's check)."""
    out = []
    only_winners = learn_from() != "all"
    for cols, result in matches:
        if only_winners and result != "human":
            continue  # only learn from players who beat the bot
        idx = match_rows(cols, delay)
        if len(idx) == 0:
            continue
        S, T = windows(cols, idx, "h_", 0), windows(cols, idx, "b_", delay)
        mode = np.full(len(idx), cols["_mode"])
        f = features(S, T, mode)
        w = match_weights(cols, result, idx)
        dist = f[:, 2] * 6.0
        if part == "aim":
            dyaw = wrap(cols["h_yaw"][idx + 2] - cols["h_yaw"][idx]) / 2.0
            dpitch = (cols["h_pitch"][idx + 2] - cols["h_pitch"][idx]) / 2.0
            y = np.stack([dyaw / 10.0, dpitch / 10.0], 1)
            keep = (dist < 6) & (np.abs(f[:, 0] * 30) < 100) & (np.abs(dyaw) < 60) & (np.abs(dpitch) < 40) & (S["item"][:, 0] != 2)
        elif part == "move":
            yr = np.radians(cols["h_yaw"][idx])
            vx = (cols["h_x"][idx + 2] - cols["h_x"][idx]) / 2.0
            vz = (cols["h_z"][idx + 2] - cols["h_z"][idx]) / 2.0
            vf = vx * -np.sin(yr) + vz * np.cos(yr)
            vs = vx * np.cos(yr) + vz * np.sin(yr)          # + = left
            fwd = np.where(vf > 0.07, 2, np.where(vf < -0.05, 0, 1))
            side = np.where(vs > 0.05, 2, np.where(vs < -0.05, 0, 1))
            jump = (cols["h_ground"][idx] > 0.5) & (cols["h_y"][idx + 1] - cols["h_y"][idx] > 0.25)
            sprint = cols["h_sprint"][idx + 1] > 0.5
            y = np.stack([fwd, side, jump, sprint], 1).astype(float)
            # knockback moves them, not their keys: leave out the ticks right after a hit
            keep = (dist < 10) & (cols["h_ground"][idx] > 0.5) & (cols["h_hurt"][idx + 1] < 5) & (cols["h_hurt"][idx] < 5)
        else:  # rod: will they cast now (and did it hook)?
            hook = cols["h_hook"]
            has_rod = (hook > 0).any() or (cols["h_item"] == 2).any()
            if not has_rod:
                continue
            cast_next = (hook[idx + 1] > 0) | (hook[idx + 2] > 0)
            hit = np.array([(hook[i + 1:min(i + 27, len(hook))] == 3).any() for i in idx])
            y = np.stack([cast_next.astype(float), hit.astype(float)], 1)
            w = w * np.where(cast_next, np.where(hit, 2.0, 0.5), 1.0)
            keep = (hook[idx] == 0) & (dist > 2) & (dist < 16)
        if keep.sum() == 0:
            continue
        raw = ({c: S[c][keep] for c in SNAP_COLS}, {c: T[c][keep] for c in SNAP_COLS}, mode[keep])
        out.append((f[keep], y[keep], w[keep], raw))
    return out


def read_all():
    files = sorted(glob.glob(os.path.join(REC, "match-*.csv")))[-3000:]
    out = []
    for p in files:
        try:
            m = read_match(p)
        except OSError:
            continue
        if m is not None:
            out.append(m)
    return out


# ---------------------------------------------------------------- training
def fit(X, Y, W, loss_kind, n_out, hidden, seed, max_epochs=200, cols=None):
    """Trains one small network; returns (net as JSON, validation loss, run function, training data)."""
    import torch
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    torch.manual_seed(seed)
    rs = np.random.RandomState(seed)
    if cols is not None:
        X = [x[:, cols] for x in X]
    order = rs.permutation(len(X))
    n_val = max(1, len(X) // 10)
    val_m, tr_m = order[:n_val], order[n_val:]
    if len(tr_m) == 0:
        tr_m = val_m
    cat = lambda A, m: np.concatenate([A[i] for i in m])
    xt, yt, wt = cat(X, tr_m), cat(Y, tr_m), cat(W, tr_m)
    xv, yv, wv = cat(X, val_m), cat(Y, val_m), cat(W, val_m)
    mean, std = xt.mean(0), xt.std(0) + 1e-3
    T = lambda a: torch.tensor(a, dtype=torch.float32, device=dev)
    xt_, yt_, wt_ = T((xt - mean) / std), T(yt), T(wt)
    xv_, yv_, wv_ = T((xv - mean) / std), T(yv), T(wv)
    net = torch.nn.Sequential(
        torch.nn.Linear(xt.shape[1], hidden), torch.nn.ReLU(),
        torch.nn.Linear(hidden, hidden), torch.nn.ReLU(),
        torch.nn.Linear(hidden, n_out)).to(dev)
    opt = torch.optim.Adam(net.parameters(), lr=1e-3, weight_decay=1e-5)
    ce = torch.nn.functional.cross_entropy
    bce = torch.nn.functional.binary_cross_entropy_with_logits

    def loss_fn(out, y, w):
        if loss_kind == "gauss":
            mu, logstd = out[:, :2], out[:, 2:].clamp(-5, 2)
            l = (0.5 * ((y - mu) / logstd.exp()) ** 2 + logstd).sum(1)
        elif loss_kind == "move":
            l = (ce(out[:, 0:3], y[:, 0].long(), reduction="none") + ce(out[:, 3:6], y[:, 1].long(), reduction="none")
                 + bce(out[:, 6], y[:, 2], reduction="none") + 0.5 * bce(out[:, 7], y[:, 3], reduction="none"))
        elif loss_kind == "bce":
            l = bce(out[:, 0], y[:, 0], reduction="none")
        else:  # mse
            l = ((out - y) ** 2).sum(1)
        return (l * w).sum() / w.sum()

    best, best_state, bad = 1e9, None, 0
    bs = 4096
    for _ in range(max_epochs):
        net.train()
        perm = torch.randperm(len(xt_), device=dev)
        for i in range(0, len(perm), bs):
            b = perm[i:i + bs]
            opt.zero_grad()
            loss_fn(net(xt_[b]), yt_[b], wt_[b]).backward()
            opt.step()
        net.eval()
        with torch.no_grad():
            v = loss_fn(net(xv_), yv_, wv_).item()
        if v < best - 1e-4:
            best, bad = v, 0
            best_state = {k: x.detach().clone() for k, x in net.state_dict().items()}
        else:
            bad += 1
            if bad >= 8:
                break
    net.load_state_dict(best_state)
    net = net.cpu().eval()
    lin = [m for m in net if isinstance(m, torch.nn.Linear)]
    js = {"mean": mean.astype(float).tolist(), "std": std.astype(float).tolist(),
          "layers": [{"w": m.weight.detach().numpy().astype(float).tolist(), "b": m.bias.detach().numpy().astype(float).tolist()} for m in lin]}
    if cols is not None:
        js["cols"] = list(cols)

    def run(f):
        x = f[:, cols] if cols is not None else f
        with torch.no_grad():
            return net(torch.tensor((x - mean) / std, dtype=torch.float32)).numpy()

    return js, best, run, (xt, yt)


def pick_delay(matches):
    """How far behind do players see us? The delay that explains their aim best."""
    best, delay = None, 3
    for d in (0, 2, 3, 4, 5, 6, 8):
        data = build(matches, "aim", d)
        if sum(len(x[0]) for x in data) < MIN_ROWS:
            continue
        _, v, _, _ = fit([x[0] for x in data], [x[1] for x in data], [x[2] for x in data], "gauss", 4, 64, 999, max_epochs=25)
        log(f"  reaction delay {d} ticks: fit {v:.3f}")
        if best is None or v < best:
            best, delay = v, d
    return delay


def make_tests(data, runs):
    tests = []
    for _ in range(6):
        S, T, mode = random.choice(data)[3]
        j = random.randrange(len(mode))
        snap = lambda d: [[float(d[c][j, k]) for c in SNAP_COLS] for k in range(HIST)]
        one = lambda d: {c: d[c][j:j + 1] for c in SNAP_COLS}
        f = features(one(S), one(T), mode[j:j + 1])
        tests.append({"s": snap(S), "t": snap(T), "mode": int(mode[j]), "f": f[0].tolist(),
                      "out": {k: r(f)[0].astype(float).tolist() for k, r in runs.items()}})
    return tests


def train_part(part, matches, version, delay):
    """Trains one part; returns (model file contents, None), or (None, why) if there isn't enough material yet."""
    data = build(matches, part, delay)
    X, Y, W = [x[0] for x in data], [x[1] for x in data], [x[2] for x in data]
    rows = sum(len(x) for x in X)
    model = {"kind": part, "version": version, "delay": delay, "rows": int(rows), "nets": {}}
    runs = {}
    if part in ("aim", "move"):
        if rows < MIN_ROWS:
            return None, f"not enough fighting for {part} yet ({rows} ticks, need {MIN_ROWS})"
        hidden = [128, 256][version % 2]
        net, v, run, _ = fit(X, Y, W, "gauss" if part == "aim" else "move", 4 if part == "aim" else 8, hidden, version)
        model["nets"]["main"] = net
        runs["main"] = run
        model["val_loss"] = v
    else:
        casts = int(sum(y[:, 0].sum() for y in Y) / 2) if Y else 0
        if casts < MIN_CASTS:
            return None, f"not enough rod casts yet ({casts}, need {MIN_CASTS})"
        net, v, run, _ = fit(X, [y[:, :1] for y in Y], W, "bce", 1, 64, version)
        # per tick: how often they really cast vs what the (success-weighted) net says - the mod scales by this
        p = 1 / (1 + np.exp(-run(np.concatenate(X))[:, 0]))
        model["rate_scale"] = float(np.concatenate(Y)[:, 0].mean() / max(p.mean(), 1e-6))
        model["nets"]["cast"] = net
        runs["cast"] = run
        model["val_loss"] = v
        # aim at the moment of casts that hooked: the angle off a straight line at them (lead, height)
        ax, ay, aw = [], [], []
        for cols, result in matches:
            hook = cols["h_hook"]
            c = np.where((hook[1:] > 0) & (hook[:-1] == 0))[0]  # the tick before the hook appeared
            if len(c):
                c = c[np.array([(hook[i + 1:i + 27] == 3).any() for i in c], dtype=bool)]
            if len(c):
                c = c[(c - delay >= cols["_seg"][c])]
            if len(c) == 0:
                continue
            S, T = windows(cols, c, "h_", 0), windows(cols, c, "b_", delay)
            f = features(S, T, np.full(len(c), cols["_mode"]))
            ax.append(f); ay.append(np.stack([-f[:, 0] * 3.0, -f[:, 1] * 3.0], 1)); aw.append(np.ones(len(c)))
        hits = sum(len(a) for a in ax)
        if hits >= MIN_HIT_CASTS:
            net2, _, run2, _ = fit(ax, ay, aw, "mse", 2, 32, version, cols=ROD_AIM_IDX)
            model["nets"]["aim"] = net2
            runs["aim"] = run2
        model["hit_casts"] = hits
    model["tests"] = make_tests(data, runs)
    return model, None


# ---------------------------------------------------------------- tactics: the bot's own fight decisions
# Every few ticks in a fight the bot picks one option per head; what followed (hits landed minus hits taken, sooner
# counting more, plus how good the position it led to was) is how good that choice was in that situation. Networks
# learn to predict it for every option; the bot picks the best one, and explores where they're unsure.
# Keep these identical to Tactics.kt.
TAC_HEADS = [("move", 10), ("hit", 5), ("jump", 3), ("click", 2), ("item", 3)]
N_MEM = 9
N_TAC = N_FEATURES + 24 + N_MEM
TAC_SNAP = SNAP_COLS + ["sprint", "use"]
MIN_DECISIONS = 2500
# Offline check: the newest 15% of matches are held out of training, and a model only goes to a live test if, there,
# following its overrides scored better than not following them. Every tactics model tested live 19-20.12 lost
# (38%, 12%, -1.8 SE...): this weeds those out without spending ~40 games on each.
OFFLINE_HOLD = 0.15
OFFLINE_MIN_EST = 0.02
# What wins Classic (the user's list): clean hits (not traded), crits (more damage), first hits, rods that turn into
# hits. The reward counts health dealt - taken (crits and sword hits weigh what they really do, a rod tap little),
# plus a bonus for a clean hit and a penalty for a clean hit taken, plus a little for a landed rod / against theirs.
HP_PER_HIT = 2.5         # health one sword hit takes, roughly: the reward's unit
CLEAN_BONUS = 0.5        # extra for a hit with no hit back within TRADE_TICKS (and the same off for theirs)
TRADE_TICKS = 10
ROD_BONUS = 0.25         # our hook on them / theirs on us
# Hindsight labels: in every recorded match (hand-written play too), what the bot actually did every 3 ticks within
# 10 blocks - which way it moved, whether it cast, whether it jumped - is a decision with an outcome. That lets the
# tactics learn from all the games already played, not only the ones where they were trying options.
HINDSIGHT = True
HINDSIGHT_W = 0.5
HINDSIGHT_MATCHES = 800  # newest matches read for hindsight labels (training time)
GAMMA = 0.93
HORIZON = 30
LOOKAHEAD = 0.5          # weight of the position a choice leads to (learned value 1.5 s later)
FIGHT_CREDIT = 0.6       # weight of the match result (fading over ~20 s back from the end)
# the bot only overrides its own play where the networks expect at least this much better (reward units, about a
# third of a hit): small predicted gains are mostly noise, and following them is how a model with a few good ideas
# ends up worse overall
TAC_MARGIN = 0.15
TAC_PARTS_TRY = [("movement", [1, 1, 1, 1, 0]), ("rod/sword choice", [0, 0, 0, 0, 1])]
ENSEMBLE = 3             # networks per model: where they disagree, the bot is unsure (and explores there)


def opp_memory(cols):
    """What the bot has seen of THIS opponent so far this match, at every row (keep identical to Learn.kt OppMemory):
    rod casts per minute, strafe switches per second, how often they jump-reset, how often they back off up close,
    their share of the hits, how often they sprint up close, how far away they rod from, how long the fight has gone,
    and our ping."""
    n = len(cols["tick"])
    out = np.zeros((n, N_MEM))
    tick = cols["tick"]
    hx, hz, hy = cols["h_x"], cols["h_z"], cols["h_y"]
    bx, bz = cols["b_x"], cols["b_z"]
    hk, hh, bh = cols["h_hook"], cols["h_hurt"], cols["b_hurt"]
    hg, hsp = cols["h_ground"], cols["h_sprint"]
    ping = cols.get("ping", np.zeros(n))
    C = SW = JR = H = B = AW = CL = SP = 0
    cdist = 0.0
    prev_sg = 0
    last_hit = -100
    for i in range(n):
        dx, dz = hx[i] - bx[i], hz[i] - bz[i]
        d = max(np.sqrt(dx * dx + dz * dz), 1e-6)
        sg = 0
        if i > 0 and tick[i] - tick[i - 1] == 1:
            rx, rz = dx / d, dz / d
            mx, mz = hx[i] - hx[i - 1], hz[i] - hz[i - 1]
            tang = -mx * rz + mz * rx
            sg = 1 if tang > 0.03 else (-1 if tang < -0.03 else 0)
            if sg * prev_sg == -1:
                SW += 1
            if hk[i] > 0 and hk[i - 1] == 0:
                C += 1
                cdist += d
            if hh[i] > hh[i - 1]:
                H += 1
                last_hit = i
            if bh[i] > bh[i - 1]:
                B += 1
            if hy[i] - hy[i - 1] > 0.25 and hg[i - 1] > 0.5 and i - last_hit <= 3:
                JR += 1
            if d < 6:
                CL += 1
                if mx * rx + mz * rz > 0.05:
                    AW += 1
                if hsp[i] > 0.5:
                    SP += 1
        prev_sg = sg
        sec = (i + 1) / 20.0
        out[i] = [C / max(sec / 60.0, 0.25) / 3.0, SW / max(sec, 5.0), (JR + 0.5) / (H + 2), (AW + 1) / (CL + 4),
                  (B + 1) / (H + B + 2), (SP + 1) / (CL + 2), (cdist + 6) / (C + 1) / 6.0, min(sec, 120.0) / 60.0,
                  ping[i] / 200.0]
    return out


def tac_features(s, t, mode, edges, mem):
    """The 37 situation inputs (bot = subject), 24 more about the exchange right now, and 9 about this opponent so
    far + ping. edges: (n,) drops next to the bot (1 front, 2 back, 4 left, 8 right). mem: (n, 9)."""
    f0 = features(s, t, mode)
    n = len(mode)
    f = np.zeros((n, N_TAC))
    f[:, :N_FEATURES] = f0
    e = N_FEATURES
    dx, dz = t["x"][:, 0] - s["x"][:, 0], t["z"][:, 0] - s["z"][:, 0]
    h = np.maximum(np.sqrt(dx * dx + dz * dz), 1e-6)
    yaw_to_us = np.degrees(np.arctan2(-dz, -dx)) - 90.0
    pitch_to_us = -np.degrees(np.arctan2(s["y"][:, 0] + 1.2 - (t["y"][:, 0] + 1.62), h))
    f[:, e + 0] = wrap(yaw_to_us - t["yaw"][:, 0]) / 30.0
    f[:, e + 1] = (pitch_to_us - t["pitch"][:, 0]) / 30.0
    tvx, tvz = t["x"][:, 0] - t["x"][:, 1], t["z"][:, 0] - t["z"][:, 1]
    f[:, e + 2] = np.sqrt(tvx * tvx + tvz * tvz) * 5.0
    f[:, e + 3] = (t["y"][:, 0] - t["y"][:, 1]) * 5.0
    f[:, e + 4] = (s["y"][:, 0] - s["y"][:, 1]) * 5.0
    th = t["hurt"][:, :40] > t["hurt"][:, 1:41]
    sh = s["hurt"][:, :40] > s["hurt"][:, 1:41]
    f[:, e + 5] = np.where(th[:, :21].any(1), th[:, :21].argmax(1), 20) / 20.0
    f[:, e + 6] = np.where(sh[:, :21].any(1), sh[:, :21].argmax(1), 20) / 20.0
    f[:, e + 7] = th[:, :10].sum(1) / 3.0
    f[:, e + 8] = sh[:, :10].sum(1) / 3.0
    k = np.arange(40)[None, :]
    since_s40 = np.where(sh.any(1), sh.argmax(1), 40)[:, None]
    since_t40 = np.where(th.any(1), th.argmax(1), 40)[:, None]
    f[:, e + 9] = (th & (k < since_s40)).sum(1) / 5.0
    f[:, e + 10] = (sh & (k < since_t40)).sum(1) / 5.0
    f[:, e + 11] = s["sprint"][:, 0]
    f[:, e + 12] = t["sprint"][:, 0]
    tsw = t["swing"][:, :21] > 0.5
    f[:, e + 13] = tsw[:, :20].sum(1) / 10.0
    f[:, e + 14] = np.where(tsw.any(1), tsw.argmax(1), 20) / 20.0
    f[:, e + 15] = t["use"][:, 0] > 0
    f[:, e + 16] = s["use"][:, 0] > 0
    f[:, e + 17] = t["hook"][:, 0] == 1
    f[:, e + 18] = s["hook"][:, 0] == 3
    for b in range(4):
        f[:, e + 19 + b] = (edges.astype(int) >> b) & 1
    f[:, e + 23] = (t["ground"][:, 0] < 0.5) & (t["y"][:, 0] - t["y"][:, 1] < 0)
    f[:, e + 24:e + 24 + N_MEM] = mem
    return f


def their_rod_hits(cols):
    """Ticks where their rod hit us. Our client never learns that another player's hook caught us (it isn't sent),
    so: we flinch while their hook is out or they hold the rod, from beyond sword range."""
    taken = np.r_[False, np.diff(cols["b_hurt"]) > 0]
    d = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
    rod = (cols["h_hook"] > 0) | (cols["h_item"] == 2)
    rodp = np.r_[False, rod[:-1]]
    return taken & (rod | rodp) & (d > 3.4)


def tick_reward(cols):
    """Per tick: (health dealt - taken) / HP_PER_HIT, + CLEAN_BONUS per clean hit landed, - per clean hit taken,
    + ROD_BONUS when our hook catches them, - when theirs catches us."""
    n = len(cols["tick"])
    landed = np.r_[False, np.diff(cols["h_hurt"]) > 0]
    taken = np.r_[False, np.diff(cols["b_hurt"]) > 0]
    dealt = np.r_[0.0, np.clip(-np.diff(cols["h_hp"]), 0, 10)] * landed
    lost = np.r_[0.0, np.clip(-np.diff(cols["b_hp"]), 0, 10)] * taken
    k = np.ones(2 * TRADE_TICKS + 1)
    near_taken = np.convolve(taken.astype(float), k, "same") > 0
    near_landed = np.convolve(landed.astype(float), k, "same") > 0
    clean_l = landed & ~near_taken
    clean_t = taken & ~near_landed
    our_hook = np.r_[False, (cols["b_hook"][1:] == 3) & (cols["b_hook"][:-1] != 3)]
    their_hook = their_rod_hits(cols)
    seg = cols["_seg"]
    fresh = np.r_[True, seg[1:] != seg[:-1]]   # no differences across breaks in the recording
    r = (dealt - lost) / HP_PER_HIT + CLEAN_BONUS * (clean_l.astype(float) - clean_t) + ROD_BONUS * (our_hook.astype(float) - their_hook)
    r[fresh] = 0.0
    return r


def hindsight_labels(cols):
    """(n, 5) actions the bot actually took, read from the recording (-1 = no label): every 3rd tick within 10 blocks,
    while it isn't flinching (knockback isn't a choice). move: 1 forward, 2 forward+left, 3 forward+right, 4 left,
    5 right, 6 back, 7 back+left, 8 back+right, 9 standing (from its movement over the next 3 ticks relative to the opponent); jump: 0 grounded / 1 jumped;
    item: 1 started a cast, 0 stayed on the sword, 2 started drawing the bow. Keep the move numbering = Tactics.kt."""
    n = len(cols["tick"])
    out = np.full((n, 5), -1, dtype=float)
    if n < 10:
        return out
    seg = cols["_seg"]
    bx, bz, by = cols["b_x"], cols["b_z"], cols["b_y"]
    hx, hz = cols["h_x"], cols["h_z"]
    i = np.arange(0, n - 3, 3)
    i = i[seg[i + 3] == seg[i]]
    dx, dz = hx[i] - bx[i], hz[i] - bz[i]
    d = np.sqrt(dx * dx + dz * dz)
    ok = (d <= 10.0) & (d > 0.5) & (cols["b_hurt"][i] == 0) & (cols["b_hurt"][i + 3] == 0)
    i, dx, dz, d = i[ok], dx[ok], dz[ok], d[ok]
    if len(i) == 0:
        return out
    ux, uz = dx / d, dz / d
    mx, mz = (bx[i + 3] - bx[i]) / 3.0, (bz[i + 3] - bz[i]) / 3.0
    fwd_c = mx * ux + mz * uz
    lat = mx * -uz + mz * ux          # + = to the right of the line to them
    fwd, back = fwd_c > 0.08, fwd_c < -0.08
    left, right = lat < -0.05, lat > 0.05
    mv = np.full(len(i), -1)
    mv[fwd & ~left & ~right] = 1
    mv[fwd & left] = 2
    mv[fwd & right] = 3
    mv[~fwd & ~back & left] = 4
    mv[~fwd & ~back & right] = 5
    mv[back & ~left & ~right] = 6
    mv[back & left] = 7
    mv[back & right] = 8
    mv[~fwd & ~back & ~left & ~right] = 9
    gr = cols["b_ground"][i] > 0.5
    jumped = gr & ((by[i + 1] - by[i] > 0.2) | (by[i + 2] - by[i] > 0.3))
    jp = np.where(gr, jumped.astype(float), -1)
    hk, it, use = cols["b_hook"], cols["b_item"], cols["b_use"]
    cast = (hk[i] == 0) & ((hk[i + 1] == 1) | (hk[i + 2] == 1) | (hk[i + 3] == 1))
    bow = (it[i] == 3) & (use[i] == 0) & ((use[i + 1] > 0) | (use[i + 2] > 0) | (use[i + 3] > 0))
    sword = (it[i] == 1) & (hk[i] == 0) & ~cast
    item = np.full(len(i), -1)
    item[sword] = 0
    item[cast] = 1
    item[bow] = 2
    out[i, 0] = mv
    out[i, 2] = np.where(mv >= 0, jp, -1)
    out[i, 4] = item
    return out


def build_tac(matches):
    out = []
    first_hind = len(matches) - HINDSIGHT_MATCHES
    for mi, (cols, result) in enumerate(matches):
        if "dmove" not in cols:
            continue
        seg = cols["_seg"]
        n = len(seg)
        decided = (cols["dmove"] >= 0) | (cols["drod"] >= 0)
        hind = hindsight_labels(cols) if HINDSIGHT and mi >= first_hind else None
        use = decided | ((hind[:, 0] >= 0) | (hind[:, 4] >= 0) if hind is not None else False)
        dec = np.where(use)[0]
        dec = dec[dec + HORIZON < n]
        dec = dec[seg[dec + HORIZON] == seg[dec]]
        if len(dec) == 0:
            continue
        mem = opp_memory(cols)
        S, T = windows(cols, dec, "b_", 0, TAC_SNAP), windows(cols, dec, "h_", 0, TAC_SNAP)
        mode = np.full(len(dec), cols["_mode"])
        f = tac_features(S, T, mode, cols["edges"][dec], mem[dec])
        step = tick_reward(cols)
        g = GAMMA ** np.arange(HORIZON)
        r = np.array([(g * step[i + 1:i + 1 + HORIZON]).sum() for i in dec])
        # and the whole fight: a choice shares a little in how the match ended, more the closer to the end it was
        outcome = {"bot": 1.0, "human": -1.0}.get(result, 0.0)
        r = r + FIGHT_CREDIT * outcome * np.exp(-(n - dec) / 400.0)
        # the decision about 1.5 s later in the same stretch (for the look-ahead), as an index into this match's rows
        nxt = np.full(len(dec), -1)
        j = 0
        for q, i in enumerate(dec):
            while j < len(dec) and dec[j] < i + HORIZON:
                j += 1
            if j < len(dec) and seg[dec[j]] == seg[i] and dec[j] - i < HORIZON + 10:
                nxt[q] = j
        dmove = cols["dmove"][dec].copy()
        if cols.get("_version", 1) < 4:  # older recordings had no "bot's own fighting" option: their moves shift up one
            dmove = np.where(dmove >= 0, dmove + 1, dmove)
        a = np.stack([dmove, cols["dhit"][dec], cols["djump"][dec], cols["dclick"][dec], cols["drod"][dec]], 1)
        w = np.where(cols["explore"][dec] > 0, 1.5, 1.0)  # tried options teach the most
        if hind is not None:
            hd = ~decided[dec]
            a[hd] = hind[dec][hd]
            w = np.where(hd, HINDSIGHT_W, w)
        raw = (S, T, mode, cols["edges"][dec], mem[dec])
        out.append({"f": f, "a": a, "r": r, "next": nxt, "w": w, "raw": raw, "time": cols["_mode"]})
    return out


def train_tac(matches, version):
    import torch
    data = build_tac(matches)
    rows = sum(len(d["f"]) for d in data)
    if rows < MIN_DECISIONS:
        return None, f"not enough fight decisions for tactics yet ({rows}, need {MIN_DECISIONS})"
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    n_out = sum(k for _, k in TAC_HEADS)
    offs = np.cumsum([0] + [k for _, k in TAC_HEADS])
    allf = np.concatenate([d["f"] for d in data])
    mean, std = allf.mean(0), allf.std(0) + 1e-3

    def make_net(seed):
        torch.manual_seed(seed)
        return torch.nn.Sequential(torch.nn.Linear(N_TAC, 256), torch.nn.ReLU(), torch.nn.Linear(256, 256), torch.nn.ReLU(),
                                   torch.nn.Linear(256, n_out)).to(dev)

    def q_of(nets, f):
        x = torch.tensor((f - mean) / std, dtype=torch.float32, device=dev)
        with torch.no_grad():
            return np.mean([n(x).cpu().numpy() for n in nets], 0)

    def fit(net, pick, target, epochs):
        """pick: matches to learn from (a bootstrap sample); target: per match, the value to predict."""
        rs = np.random.RandomState(len(pick))
        order = rs.permutation(len(pick))
        n_val = max(1, len(pick) // 10)
        cat = lambda m, key: np.concatenate([data[pick[i]][key] for i in m])
        tg = lambda m: np.concatenate([target[pick[i]] for i in m])
        T = lambda x: torch.tensor(x, dtype=torch.float32, device=dev)
        xt = T((cat(order[n_val:], "f") - mean) / std); at = T(cat(order[n_val:], "a")); yt = T(tg(order[n_val:])); wt = T(cat(order[n_val:], "w"))
        xv = T((cat(order[:n_val], "f") - mean) / std); av = T(cat(order[:n_val], "a")); yv = T(tg(order[:n_val])); wv = T(cat(order[:n_val], "w"))
        opt = torch.optim.Adam(net.parameters(), lr=1e-3, weight_decay=1e-5)

        def loss_fn(out, a, y, w):
            total = 0
            for hi in range(len(TAC_HEADS)):
                ah = a[:, hi].long()
                ok = ah >= 0
                if ok.sum() == 0:
                    continue
                q = out[ok, offs[hi]:offs[hi + 1]].gather(1, ah[ok][:, None])[:, 0]
                total = total + ((q - y[ok]) ** 2 * w[ok]).sum() / w[ok].sum()
            return total

        best, best_state, bad = 1e9, None, 0
        for _ in range(epochs):
            net.train()
            perm = torch.randperm(len(xt), device=dev)
            for i in range(0, len(perm), 4096):
                bb = perm[i:i + 4096]
                opt.zero_grad()
                loss_fn(net(xt[bb]), at[bb], yt[bb], wt[bb]).backward()
                opt.step()
            net.eval()
            with torch.no_grad():
                v = float(loss_fn(net(xv), av, yv, wv))
            if v < best - 1e-4:
                best, bad = v, 0
                best_state = {k: x.detach().clone() for k, x in net.state_dict().items()}
            else:
                bad += 1
                if bad >= 8:
                    break
        net.load_state_dict(best_state)
        net.eval()
        return best

    rs = np.random.RandomState(version)
    # the newest matches are kept out of training: they're the offline check below
    n_hold = int(len(data) * OFFLINE_HOLD) if len(data) >= 50 else 0
    n_tr = len(data) - n_hold
    picks = [rs.randint(0, n_tr, n_tr) for _ in range(ENSEMBLE)]  # each net sees its own resample
    nets = [make_net(version * 10 + i) for i in range(ENSEMBLE)]
    targets = [d["r"] for d in data]
    losses = [fit(nets[i], picks[i], targets, 200) for i in range(ENSEMBLE)]
    # look-ahead: a choice is also worth the position it led to - what the networks now think of the next decision
    for _ in range(2):
        targets = []
        for d in data:
            q = q_of(nets, d["f"])
            v = q[:, offs[0]:offs[1]].max(1)     # how good the position is: the best movement from there
            boot = np.where(d["next"] >= 0, v[np.maximum(d["next"], 0)], 0.0)
            targets.append(d["r"] + LOOKAHEAD * boot)
        losses = [fit(nets[i], picks[i], targets, 40) for i in range(ENSEMBLE)]
    nets = [n.cpu().eval() for n in nets]
    dev = torch.device("cpu")

    def js(net):
        lin = [m for m in net if isinstance(m, torch.nn.Linear)]
        return {"mean": mean.astype(float).tolist(), "std": std.astype(float).tolist(),
                "layers": [{"w": m.weight.detach().numpy().astype(float).tolist(), "b": m.bias.detach().numpy().astype(float).tolist()} for m in lin]}

    run1 = lambda net: (lambda f: net(torch.tensor((f - mean) / std, dtype=torch.float32)).detach().numpy())
    q = np.mean([run1(n)(allf) for n in nets], 0)
    prefs = {}
    for hi, (hn, k) in enumerate(TAC_HEADS):
        best_a = q[:, offs[hi]:offs[hi + 1]].argmax(1)
        prefs[hn] = [round(float((best_a == a).mean()), 3) for a in range(k)]
    offline = offline_check(data[n_tr:], lambda f: np.mean([run1(n)(f) for n in nets], 0), offs) if n_hold else None
    tests = []
    for _ in range(6):
        d = random.choice(data)
        S, Tt, mode, edges, mem = d["raw"]
        j = random.randrange(len(mode))
        snap = lambda dd: [[float(dd[c][j, kk]) for c in TAC_SNAP] for kk in range(HIST)]
        one = lambda dd: {c: dd[c][j:j + 1] for c in TAC_SNAP}
        f = tac_features(one(S), one(Tt), mode[j:j + 1], edges[j:j + 1], mem[j:j + 1])
        tests.append({"s": snap(S), "t": snap(Tt), "mode": int(mode[j]), "edges": int(edges[j]), "mem": mem[j].tolist(),
                      "f": f[0].tolist(), "out": {f"n{i}": run1(n)(f)[0].astype(float).tolist() for i, n in enumerate(nets)}})
    model = {"kind": "tac", "version": version, "rows": int(rows), "val_loss": float(np.mean(losses)), "heads": TAC_HEADS,
             "nets": {f"n{i}": js(n) for i, n in enumerate(nets)}, "prefs": prefs, "tests": tests,
             "margin": TAC_MARGIN, "use_heads": [1, 1, 1, 1, 1], "offline": offline}
    return model, None


def offline_check(hold, qf, offs):
    """Before spending ~40 live games on a model: on matches it never trained on, in the moments where it would
    override the bot's own choice (by more than the margin), did what was actually done score better when it happened
    to match the model's choice than when it didn't? Returns {"est", "n_follow", "n_other", "heads": {...}}."""
    out = {"heads": {}}
    tot_a, tot_b = [], []
    for hi, (hn, k) in enumerate(TAC_HEADS):
        if hn not in ("move", "item"):
            continue
        A, B = [], []
        for d in hold:
            if len(d["f"]) == 0:
                continue
            q = qf(d["f"])[:, offs[hi]:offs[hi + 1]]
            best = q.argmax(1)
            usual = 0
            gain = q[np.arange(len(q)), best] - q[:, usual]
            over = (best != usual) & (gain >= TAC_MARGIN)
            la = d["a"][:, hi]
            ok = over & (la >= 0)
            A.append(d["r"][ok & (la == best)])
            B.append(d["r"][ok & (la != best)])
        A = np.concatenate(A) if A else np.zeros(0)
        B = np.concatenate(B) if B else np.zeros(0)
        if len(A) >= 30 and len(B) >= 30:
            out["heads"][hn] = {"est": round(float(A.mean() - B.mean()), 3), "n_follow": int(len(A)), "n_other": int(len(B))}
            tot_a.append(A); tot_b.append(B)
    if tot_a:
        A, B = np.concatenate(tot_a), np.concatenate(tot_b)
        out.update(est=round(float(A.mean() - B.mean()), 3), n_follow=int(len(A)), n_other=int(len(B)))
    return out


# ---------------------------------------------------------------- fine timing (tuned by trying)
# The exact timing of the techniques: the trainer tries small changes and keeps only clear wins. Keep the names and
# defaults identical to Tune.kt.
TUNE_SPACE = {  # name: (default, low, high, step)
    "wtap_ticks": (2, 1, 4, 1),          # how long W is let go for a W-tap
    "wtap_delay": (0, 0, 2, 1),          # ticks after the hit lands before the W-tap
    "stap_ticks": (2, 1, 4, 1),
    "longwtap_ticks": (5, 3, 8, 1),
    "blockhit_ms": (85, 40, 160, 20),
    "jumpreset_delay": (0, 0, 2, 1),     # ticks after getting hit before the jump-reset
    "back_strafe_switch": (15, 8, 25, 3),
    "first_hit": (1, 0, 1, 1),           # swing the very tick they come into reach (first-hit timing)
    "first_hit_gap": (10, 4, 20, 3),     # ticks without hits that count as a fresh approach
    "first_hit_sprint": (1, 0, 1, 1),    # be sprinting when they come into reach (more knockback on the first hit)
    # Clip Style rod rhythm, kept inside what the user's clips show (about 1.5-3 rods a second, rod up 0.1-0.3 s)
    "rod_rhythm_far": (220, 160, 500, 40),  # ms between rods at range (clips: a rod about every 430ms incl. holding)
    "rod_rhythm_close": (300, 200, 800, 50),# ms between rods in close sword trades
    "rod_low": (0.5, 0.0, 0.8, 0.1),        # up close (2.5-4): aim the hook this many blocks lower (legs)
    "edge_push": (1, 0, 1, 1),              # angle knockback toward a drop behind them
    "space_ticks": (24, 0, 60, 4),          # opener: most ticks per opener it backs out while they walk in
    "swing_dist": (4.0, 3.4, 4.8, 0.2),     # swing only when they're this close (+ delay allowance)
    "reach_cap": (5.5, 4.5, 6.5, 0.5),      # most the learned "their reach" may be
    "meet_dist": (4.0, 3.6, 4.8, 0.2),      # stop backing out here and stay on the sword to swing first
    "trade_window": (12, 6, 20, 2),         # ticks: our hit within this of theirs is a trade, not an opening
    "ping_space": (4.0, 0.0, 8.0, 1.0),     # extra blocks kept per second of measured delay (above ~60 ms)
    "reach_margin": (0.5, 0.0, 1.5, 0.25),  # extra blocks kept outside the reach they have shown on our screen
    "rod_max": (10.0, 8.0, 12.0, 0.5),      # furthest it starts rodding (the clips rod as they come in)
    "rod_trip": (5.0, 4.0, 7.0, 0.5),       # ticks of closing allowed for during a rod (switch, cast, back)          # opener: ticks it may give ground when they walk in without an opening
    "rod_hold": (70, 40, 130, 15),          # ms the cast click is held
    "rod_back": (70, 30, 170, 20),          # ms after the cast before swapping back to the sword
    "rod_close_min": (2.5, 2.2, 5.0, 0.3),  # closest distance it still rods at
    "rod_close_closing": (0.1, 0.0, 0.3, 0.05),  # up close, no rod if they come in faster than this (blocks/tick)
    "rod_close_minp": (0.4, 0.2, 0.7, 0.05),     # up close, only rod if it's at least this likely to land
    "rod_jump_wait": (0, 0, 1, 1),          # vs strafe-jumpers: rod during their jump, not on the ground
    "air_lead": (1.0, 0.0, 1.6, 0.2),       # sword aim lead on airborne players (share of their locked path)
    "air_push": (1, 0, 1, 1),               # push in while they're in the air
    "opener_hold": (6.5, 5.0, 8.0, 0.5),    # opener: hold this distance instead of walking in
    "opener_rods": (3, 1, 5, 1),            # missed opener rods before it stops rodding and waits for an opening
    "opener_ms": (1500, 800, 3000, 300),
    "opener_dist": (4.5, 3.5, 5.5, 0.5),    # how far apart counts as the exchange being over
    "opener_dist_hit": (3.5, 3.0, 4.5, 0.5),# ...when it's their hit that knocked us back (rod as they chase)   # how long it waits before rodding again
    "low_hp": (6, 4, 10, 1),                # they're this low: that's an opening, and press
    "def_gap": (1, 0, 1, 1),                # gapple when low and backed out (if the kit has them)
    "gap_hp": (10, 6, 14, 2),               # health to gapple at
    "crit_entry": (1, 0, 1, 1),             # jump crit on the entry hit
    "crit_lead": (7, 5, 9, 1),              # ticks before reach that the crit jump starts
    "reset_hits": (3, 2, 5, 1),             # hits taken in a row before backing out to reset
    "rod_hurt_max": (6, 0, 11, 2),          # only rod while its own hurt time is below this (11 = even mid-combo)
    "rod_lead": (0.8, 0.0, 1.4, 0.2),       # how much to lead the rod for hook flight + ping (0 = aim at them as seen)
    "rodhit_rush": (1, 0, 1, 1),            # sprint straight in when our rod hooks them
    "rodhit_delay": (0, 0, 3, 1),           # ticks to wait before the rush
    "rod_dodge": (1, 0, 3, 1),              # their hook coming: 0 nothing, 1 strafe, 2 jump, 3 both
    "dodge_ticks": (5, 3, 9, 2),            # how long the dodge strafe lasts
    "escape_hits": (3, 2, 6, 1),            # rod to break their combo after this many hits in a row (6 = never)
    "cps": (13, 10, 20, 0.5),             # clicking speed centre (Clip Style), a bit above the clips' 9-13
    "rod_wait": (3, 0, 5, 1),               # ticks the rod may wait for the aim to catch up before casting
    "rod_aim_tol": (1.0, 0.6, 1.8, 0.2),    # how close the aim must be to cast (x their half-width at that range)
    "ar_close": (0.3, 0.2, 0.45, 0.05),     # anti-rush: how fast a sword rusher must be closing (blocks/tick)
    "ar_window": (1.0, 0.4, 1.8, 0.2),      # anti-rush: cast range past the safe minimum (sword back before reach)
    "ar_use": (0.85, 0.5, 1.0, 0.1),        # anti-rush: share of rushes answered (not every time: unreadable)
    "juke_early": (2, 0, 5, 1),             # arrows: change direction this many ticks before they usually let go
    # close-range rods (inside the safe distance) only in these moments; each kept on only if it wins more
    "rw_after_hit": (1, 0, 1, 1),           # our hit just knocked them back and they're flying away
    "rw_after_ticks": (5, 2, 9, 1),         # ...within this many ticks of our hit
    "stap_close": (0.75, 0.3, 1.0, 0.1),    # share of close sword hits followed by an S-tap (no counter-hit, sprint reset)
    "stap_ms": (110, 60, 200, 20),          # how long the S-tap holds S
    "combo_ticks": (12, 8, 18, 2),          # ticks after our hit that the combo counts as ours (no rods mid-combo)
    "combo_rod_dist": (3.5, 3.0, 4.2, 0.1), # our hit carried them past this: rod them out (the combo is over)
    "rod_follow_ms": (500, 250, 900, 100),  # after a close rod lands: sword follow-up, no rod for this long
    "rod_steady": (1, 0, 1, 1),
    "rush_max_dist": (4.5, 3.5, 6.5, 0.5),
    "rhythm_pause": (0, 0, 1, 1),           # after a few missed rods, slow the rhythm for a moment (1) or keep it steady (0)
    "aggr_corner": (1, 0, 1, 1),            # cornered (wall/edge behind, no room to slide): rod them, else step in
    "aggr_outreach": (1, 0, 1, 1),          # out-reached twice: back out to rod range, or step in after their swing
    "aggr_whiff": (0, 0, 1, 1),             # they swing and miss up close: step in for a hit  # push in after a landed rod only from this close (further: keep rodding)
    "press": (1, 0, 1, 1),                  # ahead (rods / hp) or they back away: walk them down to just outside their reach
    "press_rod_ahead": (1.0, 0.0, 3.0, 0.5),   # rod score that counts as ahead
    "press_hp_ahead": (3, 1, 8, 1),         # hp lead that counts as ahead
    "ground_rod_behind": (1.0, 0.0, 3.0, 0.5), # rod score below minus this: give ground when they walk in
    "ground_hp_behind": (4, 2, 10, 1),      # hp behind by this: give ground when they walk in
    "press_pin": (1, 0, 1, 1),              # pressed them against a wall / edge: go in
    "open_on": (1, 0, 1, 1),                # go in on openings whose length covers our time to get there
    "open_margin": (0, -2, 4, 1),           # ticks of slack the opening must have beyond our arrival time
    "init_miss_close": (1.0, 0.3, 2.0, 0.2),  # momentum lost by a missed rod inside their reach + 1
    "init_miss_far": (0.4, 0.0, 1.0, 0.1),    # momentum lost by a missed rod from further out
    "init_fade_ms": (1500, 600, 3000, 200),   # how fast momentum fades back to even
    "init_give": (0.8, 0.3, 2.0, 0.2),        # momentum this far their way (close, they're on the sword): step back a moment
    "init_step": (0.8, 0.3, 2.0, 0.2),        # momentum this far our way while even: take a step forward
    "rod_score_fade_ms": (1200, 500, 3000, 200),  # how fast the rod exchange (ahead / behind on rods) fades
    "rod_first": (1, 0, 1, 1),              # going in: land a rod first when there is time for it
    "rod_first_margin": (1, -2, 5, 1),      # ticks of spare time needed beyond the rod round trip
    "follow_in": (1, 0, 1, 1),              # rod landed from 5-7: walk up behind it and throw the close rod
    "follow_dist": (4.0, 3.4, 4.8, 0.2),    # how close the follow-in goes before the close rod
    "no_mid_rod": (0, 0, 1, 1),             # no standing and rodding between follow_dist and their reach
    "hit_out": (1, 0, 1, 1),                # after our hit (they recover) / losing the trade: back out, don't press
    "hit_out_hits": (2, 1, 4, 1),           # hits in a row before backing out even mid-combo
    "hit_out_ticks": (8, 4, 40, 2),         # ticks it backs out for
    "close_norod": (1, 0, 1, 1),            # no rods inside close_norod_dist while a sword exchange is on
    "close_norod_dist": (3.5, 3.0, 4.2, 0.1),
    "bow_entry_dist": (9, 6, 14, 1),        # they're on the bow: go in only from this close
    "hit_out_diag": (1, 0, 1, 1),           # back out diagonally (S + the open side), not in a straight line
    "chase_counter": (1, 0, 1, 1),          # chased while backing out: turn and hit them as they run in
    "chase_dist": (3.3, 2.8, 3.8, 0.1),     # ...once they're this close
    "norod_top": (6.0, 5.0, 6.4, 0.1),      # no-rod band top before their hit distance is known
    "norod_margin": (0.5, 0.0, 1.0, 0.1),   # no-rod band top = where they hit us from (80th pct) + this
    "early_reel": (1, 0, 1, 1),             # a hook that clearly missed at 4-7.5 is reeled in at once
    "poke_entry": (0, 0, 1, 1),             # they poke us with bow/rod from range: walk in (lost HP on average)
    "outreach_step": (0, 0, 1, 1),          # out-reached with no room: step in after their swing (lost HP)
    "band_all": (1, 0, 1, 1),               # no rod of any kind inside where they hit us from
    "follow_meet": (1, 0, 1, 1),            # backing out but they keep up: turn and meet them
    "fight_dist": (4.0, 3.4, 4.5, 0.1),     # under this the sword fight is on (no standing in between)
    "close_pitch_clamp": (1, 0, 1, 1),      # sword aim pitch kept on their body up close
    "trade_follow": (1, 0, 1, 1),           # rod trade (both landed): still walk ours in if we're not flinching
    "follow_vs_rod": (1, 0, 1, 1),          # follow a landed rod in even when they're on the rod
    "hook_wait": (1, 0, 1, 1),  # don't walk in while our hook is still in the air
    "miss_hold_ms": (600, 0, 1200, 100),  # after our rod misses: no pressing for this long (ms)
    "follow_max": (8.0, 4.0, 9.0, 0.25),  # follow a landed rod in (press) from this close
    "enter_max": (5.0, 4.0, 7.0, 0.25),  # go in on an opening only from this close (turned / low excepted)
    "meet_max": (4.6, 4.0, 6.0, 0.1),  # meet them only from this close (or when they sprint in)
    "crit_max": (4.6, 3.8, 5.5, 0.1),  # jump crit in only from this close
    "band_low_walk": (4.0, 3.5, 4.6, 0.1),  # no rods from here up while their sword is up and they walk in
    "cast_recheck": (1, 0, 1, 1),  # call the rod off at the cast if they walked inside where they hit us from
    "back_tap": (1, 0, 1, 1),  # backing out: tap A / D at an angle instead of one side
    "out_far": (0, 0, 1, 1),  # after the hits, back out all the way to rod range (the clips), not just out of sword range
    "no_backpedal": (1, 0, 1, 1),  # they walk at our back-out -> stop backing (meet or stand), don't eat hits backpedalling
    "backpedal_ticks": (2, 1, 6, 1),  # ticks of them coming before we stop backing
    "backpedal_closing": (0.08, 0.03, 0.2, 0.01),  # how fast they must be coming (blocks/tick)
    "dodge_on_switch": (1, 0, 1, 1),  # reverse our strafe the moment they pull the rod facing us
    "dodge_range": (10.0, 6.0, 12.0, 0.5),  # react to a flying hook from this far (was 6: too late)
    "dodge_cone": (0.88, 0.8, 0.97, 0.01),  # how straight at us the hook must be heading
    "rod_fast": (1, 0, 1, 1),  # Jack pace: tighter rod swaps / cast timing
    "miss_pause": (0, 0, 1, 1),  # pause rods / pressing after a miss (user: no)
    "rod_cancel_dist": (3.8, 2.0, 4.5, 0.25),  # call a rod off only if they step inside this
    "ride_always": (1, 0, 1, 1),  # always hold the rod until the hook arrives (else close rods were swapped away = dead hook)
    "open_max": (5.0, 4.0, 6.5, 0.25),  # take a sword opening only from this close
    "open_cap": (1, 0, 1, 1),  # use open_max at all
    "open_len_cap": (12.0, 6.0, 20.0, 1.0),  # cap on learned opening lengths (ticks)
    "open_rod": (1, 0, 1, 1),  # opening too far for the sword: rod it if the hook gets there in time
    "bow_endgame": (1, 0, 1, 1),  # end game: bow a low opponent from closer range
    "bow_end_hp": (6.0, 2.0, 10.0, 1.0),  # their hp at or under this = end game
    "bow_end_min": (7.0, 5.5, 9.0, 0.5),  # closest it starts a bow shot in the end game
    "move_flow": (1, 0, 1, 1),  # switch movement every ~1-2 s: strafe / head on / zig-zag
    "mv_strafe": (0.4, 0.0, 1.0, 0.05),  # weight: circle strafe
    "mv_head": (0.35, 0.0, 1.0, 0.05),  # weight: straight at them, no A/D
    "mv_zig": (0.25, 0.0, 1.0, 0.05),  # weight: short A/D swaps
    "press_rods": (1, 0, 1, 1),  # keep rodding while pressing a far landed rod in
    "rod_tempo": (1, 0, 1, 1),  # vary the rod pace in stretches (2.3/s is a base, not every time)
    "tempo_min": (1.0, 0.8, 2.0, 0.1),  # fastest stretch: gap x this
    "tempo_max": (3.0, 1.5, 4.0, 0.1),  # slowest stretch: gap x this
    "rod_floor": (6.0, 3.5, 7.0, 0.1),  # no new rod closer than this at someone on the sword (unless they fly away)
    "crit_after_rod": (1, 0, 1, 1),  # jump crit in right after our rod lands (the rod stopped them)
    "fight_crit": (0, 0, 1, 1),  # jump crits in sword fights, timed to their hit-immunity running out
    "crit_fight_lead": (4.0, 2.0, 7.0, 0.5),  # ticks after our hit to jump, before taking our delay off
    "trade_out": (0, 0, 1, 1),  # we hit, they hit back -> back out right away
    "out_rod": (1, 0, 1, 1),  # back-out clears their range -> rod straight away
    "follow_sword": (1, 0, 1, 1),  # followed a landed rod in and no close rod allowed: go in with the sword
    "follow_sword_ticks": (16, 6, 30, 2),  # only this soon after our rod landed
    "bow_zig": (1, 0, 1, 1),  # zig-zag while they draw a bow at us
    "zone_all": (1, 0, 1, 1),
    "blockhit_on": (1, 0, 1, 1),  # block right after our sword hit lands
    "blockhit_rate": (0.55, 0.2, 0.9, 0.1),
    "rush_hold": (1, 0, 1, 1),  # they charge from rod range: stop walking in, let them come
    "rush_hold_closing": (0.2, 0.1, 0.35, 0.05),
    "rush_hold_max": (9.5, 7, 12, 0.5),
    "commit_fresh_only": (0, 0, 1, 1),  # go in at 4-6 only off our landed rod, else sidestep and let them come
    "rush_reach": (1, 0, 1, 1),  # rush after a rod only if we arrive before they recover
    "rush_slack": (3, 0, 8, 1),
    "jump_reset": (1, 0, 1, 1),  # jump on the tick a sword hit's knockback lands: less knockback, trade back
    "jump_reset_rate": (0.85, 0.5, 1.0, 0.05),
    "jump_reset_jitter": (0, 0, 2, 1),  # 0-N ticks late, so it isn't the exact same tick every time
    "hit_strafe_flip": (1, 0, 1, 1),  # flip strafe direction after a sword hit
    "escape_commit": (0, 0, 1, 1),
    "wall_look": (1, 0, 1, 1),  # look further back / diagonally for walls
    "wall_look_dist": (2.2, 1.2, 3.2, 0.2),
    "wall_slide": (1, 0, 1, 1),  # wall behind: strafe along it to the open side
    "wall_slide_prio": (12, 6, 16, 2),  # comboed and the escape rod is blocked: go in and fight  # fight_dist..rod_floor at a sword facing us: commit in or leave, never linger
    "trade_rerod": (1, 0, 1, 1),  # even rod trade: rod them again as they come in
    "tac_neutral": (1, 0, 1, 1),  # learned tactics also decide outside the sword fight (opener / entry / reset)
    "tac_move_max": (9.0, 8.0, 14.0, 0.5),
    "tac_free": (1, 0, 1, 1),  # learned rod choices skip the hand-written no-rod rules
    "aim_speed": (1.0, 0.7, 2.5, 0.1),
    "orig_approach": (0, 0, 1, 1),  # the original bot's approach: always walk in, no waiting/spacing (rods keep going)
    "orig_rod_bands": (0, 0, 1, 1),  # ...and rods only at the original's 5.7-6.5 / 9-9.5 (off: the full rod rhythm)
    "orig_rod_lo": (5.7, 5.0, 6.5, 0.1),
    "orig_rod_hi": (6.5, 6.0, 7.5, 0.1),
    "cbreak": (1, 0, 1, 1),  # comboed up close: strafe hard, block, hit back
    "cbreak_hits": (2, 2, 4, 1),  # after this many hits in a row
    "cbreak_ticks": (14, 6, 24, 2),  # how long
    "cbreak_switch": (5, 3, 10, 1),  # ticks between strafe switches
    "cbreak_hitback": (3.2, 2.6, 4.0, 0.2),  # walk in only within this (to hit back)
    "rod_push": (1, 0, 1, 1),  # rodded from range: close the gap instead of strafing on the spot
    "rod_push_min": (5.0, 4.0, 8.0, 0.5),  # only from this far
    "rod_push_after": (1, 1, 3, 1),  # after this many of their rods within 5 s
    "rod_push_ticks": (12, 6, 20, 2),  # how long to push in
    "border_aware": (1, 0, 1, 1),  # treat the world border as a wall and work back to the middle near it
    "border_margin": (1.0, 0.5, 2.5, 0.25),  # a probe this close to the border counts as blocked
    "border_escape": (5.0, 3.0, 9.0, 0.5),  # this close to the border: work back toward the middle  # aim turn speed cap multiplier  # learned movement within this distance
    "rod_fix_rate": (0.3, 0.0, 0.6, 0.1),   # how strongly each hook's measured miss shifts the next rod's aim             # clip rod: steady aim, thrown at once (1) or the old swing-and-wait aim (0)
    "rod_close_ok": (0.45, 0.3, 0.7, 0.05), # close rods land this often: no slow-down after a close miss
    "walkin_rod": (1, 0, 1, 1),             # someone walks in without us landing anything: rod them (1) or step in (0)
    "entry_their_miss": (0, 0, 1, 1),       # their rod missing counts as an opening (only while ahead in rods)
    "rw_not_sword": (1, 0, 1, 1),           # they aren't holding a sword
    "rw_turned": (1, 0, 1, 1),              # they're turned away from us
    "rw_rodded_back": (0, 0, 1, 1),         # their rod just hooked us: rod straight back
}


# no narrow limits on what the tuning may try: every numeric range widened by half its width each side (never below 0
# where it started at 0 or above; on/off switches untouched)
for _k, (_d, _lo, _hi, _st) in list(TUNE_SPACE.items()):
    if (_lo, _hi, _st) == (0, 1, 1):
        continue
    _w = (_hi - _lo) * 0.5
    _nlo = _lo - _w
    if _lo >= 0:
        _nlo = max(0, _nlo)
    TUNE_SPACE[_k] = (_d, round(_nlo, 3), round(_hi + _w, 3), _st)


def tune_params(name):
    if name == "none":
        return {k: v[0] for k, v in TUNE_SPACE.items()}
    try:
        with open(os.path.join(MODELS, name + ".json")) as fh:
            saved = json.load(fh)["params"]
        # older timing sets lack newer settings: fill them with the defaults
        # (and values saved before a range changed are pulled back inside the current range)
        return {k: min(v[2], max(v[1], saved.get(k, v[0]))) for k, v in TUNE_SPACE.items()}
    except (OSError, ValueError, KeyError):
        return {k: v[0] for k, v in TUNE_SPACE.items()}


# ---------------------------------------------------------------- where the HP goes (plan-stats.csv)
PHASE_KEYS = {
    "opener": ["rod_max", "rod_trip", "space_ticks", "meet_dist", "ping_space", "trade_window", "reach_margin", "reach_cap", "swing_dist", "opener_hold", "opener_rods", "opener_ms", "rod_rhythm_far", "rod_lead", "rod_low", "rod_wait", "rod_aim_tol",
               "juke_early", "rod_dodge", "dodge_ticks", "ar_close", "ar_window", "ar_use", "opener_dist", "opener_dist_hit",
               "rod_close_ok", "walkin_rod", "entry_their_miss", "aggr_corner", "aggr_outreach", "aggr_whiff", "rush_max_dist", "press", "press_rod_ahead", "press_hp_ahead", "ground_rod_behind", "ground_hp_behind", "press_pin", "open_on", "open_margin", "init_miss_close", "init_miss_far", "init_fade_ms", "init_give", "init_step", "rod_score_fade_ms", "rod_first", "rod_first_margin", "follow_in", "follow_dist", "no_mid_rod", "hit_out", "hit_out_hits", "hit_out_ticks", "close_norod", "close_norod_dist", "bow_entry_dist", "hit_out_diag", "chase_counter", "chase_dist", "norod_top", "norod_margin", "early_reel", "poke_entry", "outreach_step", "band_all", "follow_meet", "fight_dist", "close_pitch_clamp", "trade_follow", "follow_vs_rod", "hook_wait", "miss_hold_ms", "follow_max", "enter_max", "meet_max", "crit_max", "band_low_walk", "cast_recheck", "back_tap", "out_far", "no_backpedal", "backpedal_ticks", "backpedal_closing", "dodge_on_switch", "dodge_range", "dodge_cone", "rod_fast", "miss_pause", "rod_cancel_dist", "ride_always", "open_max", "open_cap", "open_len_cap", "open_rod", "bow_endgame", "bow_end_hp", "bow_end_min", "move_flow", "mv_strafe", "mv_head", "mv_zig", "press_rods", "rod_tempo", "tempo_min", "tempo_max", "rod_floor", "crit_after_rod", "fight_crit", "crit_fight_lead", "trade_out", "out_rod", "follow_sword", "follow_sword_ticks", "bow_zig", "zone_all", "blockhit_on", "blockhit_rate", "rush_hold", "rush_hold_closing", "rush_hold_max", "commit_fresh_only", "rush_reach", "rush_slack", "jump_reset", "jump_reset_rate", "jump_reset_jitter", "hit_strafe_flip", "escape_commit", "wall_look", "wall_look_dist", "wall_slide", "wall_slide_prio", "trade_rerod", "tac_neutral", "tac_move_max", "tac_free", "aim_speed", "border_aware", "border_margin", "border_escape", "rod_push", "rod_push_min", "rod_push_after", "rod_push_ticks", "cbreak", "cbreak_hits", "cbreak_ticks", "cbreak_switch", "cbreak_hitback", "orig_approach", "orig_rod_bands", "orig_rod_lo", "orig_rod_hi"],
    "entry": ["edge_push", "crit_entry", "crit_lead", "rodhit_rush", "rodhit_delay", "low_hp", "air_push", "first_hit"],
    "fight": ["wtap", "stap", "longwtap", "blockhit", "jumpreset", "back_strafe_switch", "rod_rhythm_close", "rod_close_min",
              "rod_close_closing", "rod_close_minp", "rw_after_hit", "rw_after_ticks", "rw_not_sword", "rw_turned",
              "rw_rodded_back", "air_lead", "cps", "rod_hurt_max", "stap_close", "stap_ms", "combo_ticks", "combo_rod_dist", "rod_follow_ms"],
    "reset": ["reset_hits", "escape_hits", "def_gap", "gap_hp"],
}
PLAN_STATS = os.path.join(HERE, "plan-stats.csv")


def read_plan_stats(last=80):
    rows = []
    try:
        with open(PLAN_STATS) as fh:
            for line in fh:
                p = line.strip().split(",")
                if len(p) < 13 or p[0] == "time":
                    continue
                try:
                    nums = [float(x) if x != "" else float("nan") for x in p[:16]]
                    rows.append(nums + [p[16] if len(p) > 16 else ""])
                except ValueError:
                    pass
    except OSError:
        pass
    return rows[-last:]


def phase_losses(rows):
    """net HP per phase (dealt - taken), summed over the rows"""
    out = {}
    for i, ph in enumerate(["opener", "entry", "fight", "reset"]):
        taken = sum(r[2 + 2 * i] for r in rows)
        dealt = sum(r[3 + 2 * i] for r in rows)
        out[ph] = (taken, dealt)
    return out


CLIP_RODS_PER_S = 2.3     # the clips (Jack_O_Lantern): rods a second within 9 blocks
CLIP_ROD_SHARE = 0.45     # ...and share of the time on the rod
CLIP_ROD_HIT = 0.30       # ...and share of the rods that land (counted by eye in the clip: about 4-6 of 17)
CLIP_CLOSER = 0.15        # a change that brings the rod rhythm this much closer to the clips is kept even without
                          # winning more - as long as it doesn't win clearly less (z above CLIP_NOT_WORSE)
CLIP_NOT_WORSE = -0.5


def load_clip_profile():
    """the clip targets live in clip-profile.txt (edit it to move the target; written with the defaults once)"""
    global CLIP_RODS_PER_S, CLIP_ROD_SHARE, CLIP_ROD_HIT
    path = os.path.join(HERE, "clip-profile.txt")
    if not os.path.exists(path):
        try:
            with open(path, "w") as fh:
                fh.write("# what the bot is steered toward (from the clips). rods a second within 9 blocks, share of the time\n"
                         f"# holding the rod within 9 blocks, share of rods that land\nrods_per_s={CLIP_RODS_PER_S}\nrod_share={CLIP_ROD_SHARE}\n"
                         f"rod_hit={CLIP_ROD_HIT}\n")
        except OSError:
            pass
        return
    try:
        with open(path) as fh:
            for l in fh:
                l = l.split("#")[0].strip()
                if "=" in l:
                    k, v = (x.strip() for x in l.split("=", 1))
                    if k == "rods_per_s":
                        CLIP_RODS_PER_S = float(v)
                    elif k == "rod_share":
                        CLIP_ROD_SHARE = float(v)
                    elif k == "rod_hit":
                        CLIP_ROD_HIT = float(v)
    except (OSError, ValueError):
        pass


ROD_BETTER = 0.06     # a change whose rods land this much more often (share of casts) is kept without winning more


def rod_rate(model, since):
    """(landed, casts) of one setup's rods since a time, from rod-casts.csv"""
    try:
        with open(os.path.join(HERE, "rod-casts.csv")) as fh:
            rows = [l.strip().split(",") for l in fh.readlines()[1:]]
        sel = [r for r in rows if len(r) >= 8 and int(r[0]) >= since and r[7] == model.replace(",", ";")]
        return sum(int(r[6]) for r in sel), len(sel)
    except (OSError, ValueError):
        return 0, 0


def kept_rhythm(st, n=40):
    """(rods/s, rod share) of the kept setup over its recent games, or None"""
    try:
        t = tag(st["kept"]).replace(",", ";")
        rows = [r for r in read_plan_stats(100000) if r[-1] == t][-n:]
        return rhythm(rows) if len(rows) >= 8 else None
    except Exception:
        return None


def rhythm(rows):
    """(rods/s, share of time on the rod) within 9 blocks, over rows that have the numbers"""
    rows = [r for r in rows if len(r) >= 16 and r[14] == r[14] and r[14] > 0]
    if not rows:
        return None
    ticks = sum(r[14] for r in rows)
    return sum(r[13] for r in rows) / (ticks / 20.0), sum(r[15] for r in rows) / ticks


def rhythm_gap(rows, model=None, since=0):
    """how far from the clips' rods (0 = spot on; 1 = e.g. half the rate): speed, time on the rod, and - once a setup
    has 40+ casts - how often they land (only falling short of the clip counts; landing more is fine)"""
    rr = rhythm(rows)
    if not rr:
        return None
    gap = abs(rr[0] - CLIP_RODS_PER_S) / CLIP_RODS_PER_S + abs(rr[1] - CLIP_ROD_SHARE) / CLIP_ROD_SHARE
    if model is not None:
        h, n = rod_rate(model, since)
        if n >= 40:
            gap += max(0.0, CLIP_ROD_HIT - h / n) / CLIP_ROD_HIT
    return gap


def key_weights():
    """keys of the phases losing the most HP get tried more often (1 = normal)"""
    rows = read_plan_stats()
    if len(rows) < 10:
        return {}
    pl = phase_losses(rows)
    net_loss = {ph: max(0.0, t - d) for ph, (t, d) in pl.items()}
    tot = sum(net_loss.values())
    if tot <= 0:
        return {}
    w = {}
    for ph, keys in PHASE_KEYS.items():
        share = net_loss[ph] / tot
        for k in keys:
            for kk in TUNE_SPACE:
                if kk == k or kk.startswith(k + "_") or kk.startswith(k):
                    w[kk] = max(w.get(kk, 1.0), 1.0 + 4.0 * share)
    return w


def plan_report():
    """lines for report.txt: where the HP goes, and how the jump crit is doing"""
    rows = read_plan_stats(200)
    if len(rows) < 3:
        return []
    pl = phase_losses(rows)
    lines = ["", f"Where the HP goes (last {len(rows)} classic games, from plan-stats.csv):"]
    for ph, (t, d) in pl.items():
        lines.append(f"  {ph:7s} dealt {d:5.0f}  taken {t:5.0f}  net {d - t:+5.0f}")
    worst = min(pl, key=lambda ph: pl[ph][1] - pl[ph][0])
    lines.append(f"  -> the trainer is aiming its tries at: {worst}")
    tries = sum(r[10] for r in rows); hits = sum(r[11] for r in rows)
    if tries:
        lines.append(f"  jump crits: {hits:.0f} landed of {tries:.0f} tried ({hits / tries * 100:.0f}%)")
    lines.append(f"  arrows it saw coming and dodged: {sum(r[12] for r in rows):.0f}")
    rr = rhythm(rows)
    if rr:
        lines.append(f"  rod rhythm within 9 blocks: {rr[0]:.2f} rods/s, {rr[1] * 100:.0f}% of the time on the rod "
                     f"(the clips: {CLIP_RODS_PER_S} rods/s, {CLIP_ROD_SHARE * 100:.0f}%)")
    try:
        with open(os.path.join(HERE, "entry-scores.txt")) as fh:
            sc = [l.rstrip("\n").split("\t") for l in fh if l.count("\t") == 2]
        lines.append("  exchanges by how it went in (avg HP swing, + = good):")
        for k, s_, n_ in sorted(sc, key=lambda x: -float(x[2])):
            n_ = float(n_)
            if n_ >= 1:
                lines.append(f"    {k:32s} {float(s_) / n_:+5.1f}  ({n_:.0f})")
    except OSError:
        pass
    lines += rod_cast_report()
    return lines


def rod_cast_report():
    """which rods land: by distance, by their sideways speed and by the moment (from rod-casts.csv)"""
    try:
        with open(os.path.join(HERE, "rod-casts.csv")) as fh:
            rows = [l.strip().split(",") for l in fh.readlines()[1:]][-1500:]
        rows = [(float(r[1]), float(r[2]), int(r[3]), int(r[4]), int(r[6])) for r in rows if len(r) >= 7]
    except (OSError, ValueError):
        return []
    if len(rows) < 20:
        return []
    def rate(sel):
        return (f"{sum(r[4] for r in sel) / len(sel) * 100:3.0f}% of {len(sel)}") if sel else "  -"
    out = ["", f"Rod casts (last {len(rows)}): landed overall {rate(rows)}  (the clip: about {CLIP_ROD_HIT * 100:.0f}%)"]
    for lo, hi in ((0, 4.5), (4.5, 6), (6, 7.5), (7.5, 9), (9, 99)):
        out.append(f"  {lo:>4}-{hi if hi < 99 else '':<4} blocks: {rate([r for r in rows if lo <= r[0] < hi])}")
    out.append(f"  they moved straight: {rate([r for r in rows if r[1] < 0.10])}   strafing: {rate([r for r in rows if r[1] >= 0.10])}"
               f"   in the air: {rate([r for r in rows if r[2]])}")
    out.append(f"  'good moment' casts: {rate([r for r in rows if r[3]])}   others: {rate([r for r in rows if not r[3]])}")
    return out


def propose_tune(st):
    """The next timing change to try: the defaults first, then small changes to what's kept (a change that was kept
    before is likely to pay again in the same direction)."""
    kept = tune_params(st["kept"]["tune"])
    tried = set(st.setdefault("tune_tried", []))
    rs = random.Random(st["next_version"])
    # how far the kept setup is from the clips' rod rhythm: if it rods too little, try shorter gaps / longer rod range
    # more often (too much: the other way)
    steer = {}
    kr = kept_rhythm(st)
    if kr:
        rate_off = (kr[0] - CLIP_RODS_PER_S) / CLIP_RODS_PER_S
        if abs(rate_off) > 0.15:
            more = rate_off < 0      # rods too little
            steer = {"rod_rhythm_far": -1 if more else 1, "rod_rhythm_close": -1 if more else 1,
                     "rod_max": 1 if more else -1, "opener_rods": 1 if more else -1}
    # rods landing less often than the clip's: try the aim keys more often (wait a little longer for the aim, tighter
    # aim tolerance; lead and low aim either way)
    try:
        h_, n_ = rod_rate(tag(st["kept"]), st.get("kept_since", 0))
        if n_ >= 40 and h_ / n_ < CLIP_ROD_HIT - 0.03:
            steer.update({"rod_wait": 1, "rod_aim_tol": -1, "rod_lead": 0, "rod_low": 0})
    except Exception:
        pass
    # With nothing kept it used to propose the plain starting timings every time - the same test 5 times in a row
    # (tune-v118/121/124/127/130, lost each time). Once that's been tried, change things from there instead.
    vary = st["kept"]["tune"] != "none" or len(tried) > 0
    # questions that need a straight answer first (each asked once): plain hand-written play fell from 59% to ~45%
    # after the anti-combo build (20-12 19:26) - does the anti-combo change help or hurt?
    done = st.setdefault("forced_done", [])
    for fname, ch in FORCED_TESTS:
        if fname in done:
            continue
        done.append(fname)
        p = dict(kept)
        changed = {}
        for k, val in ch.items():
            if k in p and p[k] != val:
                changed[k] = (p[k], val)
                p[k] = val
        if changed:
            st["tune_tried"].append(json.dumps(p, sort_keys=True))
            return p, changed
    for _ in range(200):
        p = dict(kept)
        changed = {}
        if vary:
            last = st.get("tune_last_good")
            if rs.random() < JOINT_SHARE:
                w = key_weights()
                pool = list(TUNE_SPACE)
                n_k = rs.randint(*JOINT_KEYS)
                keys = []
                while len(keys) < n_k:
                    cand = [k for k in pool if k not in keys]
                    # on/off switches flip less often in a group (one switch can change the whole style)
                    keys.append(rs.choices(cand, weights=[w.get(k, 1.0) * (0.3 if TUNE_SPACE[k][1:] == (0, 1, 1) else 1.0) *
                                                          (3.0 if k in steer else 1.0) for k in cand])[0])
            elif last and rs.random() < 0.4:
                keys = [last["key"]]
            else:
                # aim the tries at where the HP is being lost (plan-stats.csv: opener / entry / fight / reset)
                w = key_weights()
                pool = list(TUNE_SPACE)
                keys = []
                for _ in range(rs.choice([1, 1, 2])):
                    cand = [k for k in pool if k not in keys]
                    keys.append(rs.choices(cand, weights=[w.get(k, 1.0) * (3.0 if k in steer else 1.0) for k in cand])[0])
            for k in keys:
                d, lo, hi, stp = TUNE_SPACE[k]
                direction = (last["dir"] if last and last["key"] == k else
                             steer[k] if k in steer and steer[k] and rs.random() < 0.75 else rs.choice([-1, 1]))
                p[k] = round(min(hi, max(lo, p[k] + direction * stp)), 3)
                if p[k] != kept[k]:
                    changed[k] = (kept[k], p[k])
            if not changed:
                continue
        sig = json.dumps(p, sort_keys=True)
        if sig in tried and vary:
            continue
        st["tune_tried"].append(sig)
        return p, changed
    return None, {}


# ---------------------------------------------------------------- what winners do (guides the tactics' tries)
def human_decisions(cols, delay):
    """The tactics options the human (h_*) took, read from their movement, every 3 ticks within 8 blocks: a guide
    for which options to try. -1 where it can't be told."""
    n = len(cols["tick"])
    seg = cols["_seg"]
    idx = np.arange(0, n - 4, 3)
    idx = idx[(seg[idx + 4] == seg[idx]) & (idx - delay >= seg[idx])]
    dist = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
    idx = idx[dist[idx] <= 8]
    if len(idx) == 0:
        return None
    hx, hz, hy = cols["h_x"], cols["h_z"], cols["h_y"]
    rx = (cols["b_x"][idx] - hx[idx]) / np.maximum(dist[idx], 1e-6)
    rz = (cols["b_z"][idx] - hz[idx]) / np.maximum(dist[idx], 1e-6)
    vx = (hx[idx + 3] - hx[idx]) / 3.0
    vz = (hz[idx + 3] - hz[idx]) / 3.0
    toward = vx * rx + vz * rz
    yr = np.radians(cols["h_yaw"][idx])
    side = vx * np.cos(yr) + vz * np.sin(yr)  # + = left
    move = np.full(len(idx), -1)
    push = toward > 0.08
    move[push & (np.abs(side) <= 0.05)] = 1
    move[push & (side > 0.05)] = 2
    move[push & (side < -0.05)] = 3
    hold = (~push) & (toward >= -0.05)
    move[hold & (side > 0.05)] = 4
    move[hold & (side < -0.05)] = 5
    move[hold & (np.abs(side) <= 0.05)] = 9
    back = toward < -0.05
    move[back & (np.abs(side) <= 0.05)] = 6
    move[back & (side > 0.05)] = 7
    move[back & (side < -0.05)] = 8
    landed = np.r_[False, np.diff(cols["b_hurt"]) > 0]
    got_hit = np.r_[False, np.diff(cols["h_hurt"]) > 0]
    hit = np.full(len(idx), -1)
    jump = np.full(len(idx), -1)
    click = np.full(len(idx), -1)
    item = np.full(len(idx), -1)
    sp, blk, hk, sw, g = cols["h_sprint"], cols["h_block"] if "h_block" in cols else np.zeros(n), cols["h_hook"], cols["h_swing"], cols["h_ground"]
    arrow = cols["h_arrow"] if "h_arrow" in cols else np.zeros(n)
    for q, i in enumerate(idx):
        w = slice(i, min(i + 3, n))
        if landed[w].any():
            j = i + int(np.argmax(landed[w]))
            after = slice(j, min(j + 6, n))
            off = (sp[after] < 0.5).sum()
            if (blk[after] > 0.5).any():
                hit[q] = 3
            elif off >= 4:
                hit[q] = 4
            elif off >= 1:
                back_v = (hx[min(j + 3, n - 1)] - hx[j]) * rx[q] + (hz[min(j + 3, n - 1)] - hz[j]) * rz[q]
                hit[q] = 2 if back_v < -0.1 else 1
            else:
                hit[q] = 0
        if g[i] > 0.5:
            jumped = (hy[i + 1:i + 4] - hy[i:i + 3] > 0.25).any()
            recent_hit = got_hit[max(0, i - 3):i + 1].any()
            jump[q] = (2 if recent_hit else 1) if jumped else 0
        if dist[i] <= 3.3:
            click[q] = 0 if (sw[w] > 0.5).any() else 1
        if 3 <= dist[i] <= 14:
            item[q] = 1 if ((hk[i + 1:i + 4] > 0) & (hk[i:i + 3] == 0)).any() else (2 if (arrow[w] > 0).any() else 0)
    return idx, np.stack([move, hit, jump, click, item], 1)


def swap_sides(cols):
    """The same match seen from the human's side (h_ <-> b_)."""
    out = dict(cols)
    for k in list(cols):
        if k.startswith("h_"):
            out["b_" + k[2:]] = cols[k]
        elif k.startswith("b_"):
            out["h_" + k[2:]] = cols[k]
    return out


def train_prior(matches, version, delay):
    """What players who beat the bot did, situation by situation (as tactics options): the tactics try these first."""
    import torch
    X, A, W = [], [], []
    raw = []
    for cols, result in matches:
        if result != "human":
            continue
        r = human_decisions(cols, delay)
        if r is None:
            continue
        idx, a = r
        S, T = windows(cols, idx, "h_", 0, TAC_SNAP), windows(cols, idx, "b_", delay, TAC_SNAP)
        mem = opp_memory(swap_sides(cols))[idx]   # what the human has seen of the bot so far
        mode = np.full(len(idx), cols["_mode"])
        f = tac_features(S, T, mode, np.zeros(len(idx)), mem)
        X.append(f); A.append(a); W.append(match_weights(cols, result, idx))
        raw.append((S, T, mode, np.zeros(len(idx), dtype=int), mem))
    rows = sum(len(x) for x in X)
    if rows < 3000:
        return None
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    x = np.concatenate(X); a = np.concatenate(A); w = np.concatenate(W)
    mean, std = x.mean(0), x.std(0) + 1e-3
    torch.manual_seed(version)
    n_out = sum(k for _, k in TAC_HEADS)
    offs = np.cumsum([0] + [k for _, k in TAC_HEADS])
    net = torch.nn.Sequential(torch.nn.Linear(N_TAC, 128), torch.nn.ReLU(), torch.nn.Linear(128, 128), torch.nn.ReLU(),
                              torch.nn.Linear(128, n_out)).to(dev)
    opt = torch.optim.Adam(net.parameters(), lr=1e-3, weight_decay=1e-5)
    T_ = lambda v: torch.tensor(v, dtype=torch.float32, device=dev)
    xt, at, wt = T_((x - mean) / std), torch.tensor(a, dtype=torch.long, device=dev), T_(w)
    for _ in range(30):
        perm = torch.randperm(len(xt), device=dev)
        for i in range(0, len(perm), 4096):
            b = perm[i:i + 4096]
            out = net(xt[b])
            loss = 0
            for hi in range(len(TAC_HEADS)):
                ah = at[b, hi]
                ok = ah >= 0
                if ok.sum() == 0:
                    continue
                l = torch.nn.functional.cross_entropy(out[ok, offs[hi]:offs[hi + 1]], ah[ok], reduction="none")
                loss = loss + (l * wt[b][ok]).sum() / wt[b][ok].sum()
            opt.zero_grad(); loss.backward(); opt.step()
    net = net.cpu().eval()
    run = lambda f: net(torch.tensor((f - mean) / std, dtype=torch.float32)).detach().numpy()
    lin = [m for m in net if isinstance(m, torch.nn.Linear)]
    js = {"mean": mean.astype(float).tolist(), "std": std.astype(float).tolist(),
          "layers": [{"w": m.weight.detach().numpy().astype(float).tolist(), "b": m.bias.detach().numpy().astype(float).tolist()} for m in lin]}
    tests = []
    for _ in range(4):
        S, Tt, mode, edges, mem = random.choice(raw)
        j = random.randrange(len(mode))
        snap = lambda dd: [[float(dd[c][j, kk]) for c in TAC_SNAP] for kk in range(HIST)]
        one = lambda dd: {c: dd[c][j:j + 1] for c in TAC_SNAP}
        f = tac_features(one(S), one(Tt), mode[j:j + 1], edges[j:j + 1], mem[j:j + 1])
        tests.append({"s": snap(S), "t": snap(Tt), "mode": int(mode[j]), "edges": 0, "mem": mem[j].tolist(),
                      "f": f[0].tolist(), "out": {"prior": run(f)[0].astype(float).tolist()}})
    return {"kind": "tac", "version": version, "rows": int(rows), "nets": {"prior": js}, "tests": tests}


# ---------------------------------------------------------------- batch scorecard
BANDS = [("<3", 0, 3), ("3-4.5", 3, 4.5), ("4.5-6.5", 4.5, 6.5), ("6.5-10", 6.5, 10), ("10+", 10, 999)]


def match_card(cols, result):
    """One match against what wins Classic: hits clean / traded, crits, first hit, rods and what they led to, blocking,
    and health dealt / taken by distance."""
    n = len(cols["tick"])
    seg = cols["_seg"]
    fresh = np.r_[True, seg[1:] != seg[:-1]]
    landed = np.r_[False, np.diff(cols["h_hurt"]) > 0] & ~fresh
    taken = np.r_[False, np.diff(cols["b_hurt"]) > 0] & ~fresh
    dealt = np.r_[0.0, np.clip(-np.diff(cols["h_hp"]), 0, 10)] * landed
    lost = np.r_[0.0, np.clip(-np.diff(cols["b_hp"]), 0, 10)] * taken
    d = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
    dp = np.r_[d[0], d[:-1]]
    k = np.ones(2 * TRADE_TICKS + 1)
    near_t = np.convolve(taken.astype(float), k, "same") > 0
    near_l = np.convolve(landed.astype(float), k, "same") > 0
    sword = cols["b_item"] == 1
    air = cols["b_ground"] < 0.5
    air_prev = np.r_[False, air[:-1]]
    c = {"games": 1, "won": 1 if result == "bot" else 0, "lost": 1 if result == "human" else 0,
         "hits": int(landed.sum()), "taken": int(taken.sum()),
         "clean": int((landed & ~near_t).sum()), "clean_taken": int((taken & ~near_l).sum()),
         "sword_hits": int((landed & sword & (dp < 4.5)).sum()),
         "air_hits": int((landed & sword & (dp < 4.5) & (air | air_prev)).sum()),
         "first": 0, "first_any": 0}
    li, ti = np.where(landed)[0], np.where(taken)[0]
    if len(li) or len(ti):
        c["first_any"] = 1
        c["first"] = 1 if (li[0] if len(li) else 1e9) < (ti[0] if len(ti) else 1e9) else 0
    hk = cols["b_hook"]
    casts = np.where((hk[1:] == 1) & (hk[:-1] == 0))[0] + 1
    hooked = np.where((hk[1:] == 3) & (hk[:-1] != 3))[0] + 1
    c["casts"] = int(len(casts))
    c["hooked"] = int(len(hooked))
    conv = 0
    for i in hooked:
        w = slice(i + 3, min(n, i + 30))
        if (landed[w] & sword[w]).any() and not taken[i:min(n, i + 30)][:max(1, int(np.argmax(landed[w])) + 3)].any():
            conv += 1
    c["hook_to_hit"] = conv
    c["their_hooks"] = int(their_rod_hits(cols).sum())
    # combos: their hits in a row without one of ours in between (a gap over 30 ticks ends it)
    events = sorted([(i, 0) for i in li] + [(i, 1) for i in ti])
    run, last_t, c2, c3, hp_c = 0, -999, 0, 0, 0.0
    for i, who in events:
        if who == 0:
            run = 0
            continue
        run = run + 1 if i - last_t <= 30 else 1
        last_t = i
        if run == 2:
            c2 += 1
        if run == 3:
            c3 += 1
        if run >= 2:
            hp_c += float(lost[i])
    c["combo2"], c["combo3"], c["combo_hp"] = c2, c3, hp_c
    c["lost_total"] = float(lost.sum())
    close = (d < 3.5) & sword
    c["close_ticks"] = int(close.sum())
    c["block_ticks"] = int((close & (cols["b_block"] > 0.5)).sum()) if "b_block" in cols else 0
    for name, lo, hi in BANDS:
        m = (dp >= lo) & (dp < hi)
        c["dealt " + name] = float(dealt[m].sum())
        c["lost " + name] = float(lost[m].sum())
    return c


def batch_report(matches, size=20):
    """The scorecard for the newest batches of games, newest first, so a change shows up as a change in the numbers."""
    cards = []
    for cols, result in matches[-size * 4:]:
        try:
            cards.append(match_card(cols, result))
        except Exception:
            continue
    if not cards:
        return []
    batches = [cards[max(0, len(cards) - size * (b + 1)):len(cards) - size * b] for b in range(4)]
    batches = [b for b in batches if b]

    def tot(b):
        t = {}
        for c in b:
            for k, v in c.items():
                t[k] = t.get(k, 0) + v
        return t

    def pct(a, b):
        return f"{a / b * 100:.0f}%" if b else "-"

    T = [tot(b) for b in batches]
    rows = [
        ("games (won-lost)", lambda t: f"{t['games']} ({t['won']}-{t['lost']})"),
        ("win rate", lambda t: pct(t["won"], t["won"] + t["lost"])),
        ("hits landed / taken", lambda t: f"{t['hits']} / {t['taken']}"),
        ("clean hits (not traded) / theirs", lambda t: f"{t['clean']} / {t['clean_taken']}"),
        ("our hits that were clean", lambda t: pct(t["clean"], t["hits"])),
        ("first hit of the game ours", lambda t: pct(t["first"], t["first_any"])),
        ("sword hits from the air (crit chances)", lambda t: pct(t["air_hits"], t["sword_hits"])),
        ("rods: cast / hooked", lambda t: f"{t['casts']} / {t['hooked']} ({pct(t['hooked'], t['casts'])})"),
        ("hooked rods -> clean sword hit", lambda t: pct(t["hook_to_hit"], t["hooked"])),
        ("their hooks on us", lambda t: str(t["their_hooks"])),
        ("comboed: 2+ / 3+ hits in a row", lambda t: f"{t['combo2']} / {t['combo3']}"),
        ("hp lost to the 2nd+ hit of combos", lambda t: f"{t['combo_hp']:.0f} ({pct(t['combo_hp'], t['lost_total'])})"),
        ("blocking up close (share of sword ticks)", lambda t: pct(t["block_ticks"], t["close_ticks"])),
    ] + [(f"hp dealt / taken at {name}", (lambda nm: lambda t: f"{t['dealt ' + nm]:.0f} / {t['lost ' + nm]:.0f}")(name)) for name, _, _ in BANDS]
    lines = ["What wins Classic - newest batch of games first (" + ", ".join(f"batch {i + 1}" for i in range(len(T))) + "):"]
    w = max(len(r[0]) for r in rows)
    for label, f in rows:
        lines.append(f"  {label.ljust(w)}  " + "  |  ".join(f(t).ljust(14) for t in T))
    # what got worse from the batch before (so a bad change is visible at once)
    if len(T) >= 2:
        a, b = T[0], T[1]
        warn = []
        if b["hits"] and a["hits"] and a["clean"] / a["hits"] < b["clean"] / b["hits"] - 0.08:
            warn.append("fewer clean hits")
        if b["casts"] and a["casts"] and a["hooked"] / a["casts"] < b["hooked"] / b["casts"] - 0.08:
            warn.append("rods landing less")
        for name, _, _ in BANDS:
            ga = a["dealt " + name] - a["lost " + name]; gb = b["dealt " + name] - b["lost " + name]
            if ga / a["games"] < gb / b["games"] - 2:
                warn.append(f"losing more hp at {name}")
        if (a["won"] + a["lost"]) and (b["won"] + b["lost"]) and a["won"] / (a["won"] + a["lost"]) < b["won"] / (b["won"] + b["lost"]) - 0.15:
            warn.append("win rate down")
        lines.append("  worse than the batch before: " + (", ".join(warn) if warn else "nothing clear"))
    return lines


# ---------------------------------------------------------------- loss report
def loss_report(matches, results):
    """report.txt: where the bot wins and loses exchanges (share of the hits that were the bot's), by situation."""
    stats = {}

    def add(name, landed, taken):
        s_ = stats.setdefault(name, [0, 0])
        s_[0] += landed; s_[1] += taken

    fight_len = {"short (under 20 s)": [0, 0], "medium (20-45 s)": [0, 0], "long (over 45 s)": [0, 0]}
    move_names = ["its own fighting", "pushing", "pushing+strafing left", "pushing+strafing right", "holding+strafing left", "holding+strafing right", "backing off", "backing off+left", "backing off+right", "standing still"]
    for cols, result in matches[-400:]:
        n = len(cols["tick"])
        if n < 40:
            continue
        landed = np.r_[False, np.diff(cols["h_hurt"]) > 0]
        taken = np.r_[False, np.diff(cols["b_hurt"]) > 0]
        hk = cols["h_hook"]; bk = cols["b_hook"]
        rodded = np.convolve((hk == 3).astype(float), np.ones(20), "full")[:n] > 0     # their hook on us in the last 1 s
        our_rod = np.convolve((bk == 3).astype(float), np.ones(20), "full")[:n] > 0
        hpd = cols["b_hp"] - cols["h_hp"]
        dist = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
        mem = opp_memory(cols)
        strafer = mem[:, 1] > 0.8
        conds = {
            "right after getting rodded": rodded, "right after rodding them": our_rod,
            "ahead on health": hpd > 2, "even health": np.abs(hpd) <= 2, "behind on health": hpd < -2,
            "they're in the air": cols["h_ground"] < 0.5, "we're in the air": cols["b_ground"] < 0.5,
            "very close (under 2.5)": dist < 2.5, "at reach (2.5-3.5)": (dist >= 2.5) & (dist < 3.5),
            "against hard strafers": strafer, "against steady movers": ~strafer,
            "they're sprinting": cols["h_sprint"] > 0.5, "they're not sprinting": cols["h_sprint"] < 0.5,
            "while holding the rod, close (under 4.5)": (cols["b_item"] == 2) & (dist < 4.5),
            "while holding the rod, at range (4.5+)": (cols["b_item"] == 2) & (dist >= 4.5),
            "while holding the sword": cols["b_item"] == 1,
        }
        if "dmove" in cols:
            mv = cols["dmove"].copy()
            if cols.get("_version", 1) < 4:
                mv = np.where(mv >= 0, mv + 1, mv)
            for i in range(1, n):  # the move in force
                if mv[i] < 0:
                    mv[i] = mv[i - 1]
            for a, nm in enumerate(move_names):
                conds["while " + nm + " (tactics)"] = mv == a
        for name, c in conds.items():
            # what the situation was the tick before the hit
            cprev = np.r_[False, c[:-1]]
            add(name, int((landed & cprev).sum()), int((taken & cprev).sum()))
        secs = n / 20.0
        key = "short (under 20 s)" if secs < 20 else ("medium (20-45 s)" if secs < 45 else "long (over 45 s)")
        fight_len[key][0] += int(result == "bot"); fight_len[key][1] += int(result == "human")
    lines = [time.strftime("Loss report - %Y-%m-%d %H:%M"), "",
             "Share of the hits that were the bot's, by situation (worst first). 50% = even trades.", ""]
    rows_ = [(k, v[0], v[1]) for k, v in stats.items() if v[0] + v[1] >= 30]
    for name, l, t in sorted(rows_, key=lambda r: r[1] / (r[1] + r[2])):
        share = l / (l + t)
        flag = "  <-- weak spot" if share < 0.45 else ("  <-- strong" if share > 0.58 else "")
        lines.append(f"  {share * 100:5.1f}%  {name}  ({l} landed, {t} taken){flag}")
    lines += ["", "Wins by fight length:"]
    for k, (w, l) in fight_len.items():
        if w + l:
            lines.append(f"  {k}: {w}/{w + l} won ({w / (w + l) * 100:.0f}%)")
    by_tag = {}
    for r in results[-600:]:
        b_ = by_tag.setdefault(r["model"], [0, 0, 0.0])
        b_[0] += 1; b_[1] += (r["won"] or 0); b_[2] += game_score(r)
    lines += ["", "Recent games by setup (games, win rate, score):"]
    for k, (n_, w, sc) in sorted(by_tag.items(), key=lambda kv: -kv[1][0]):
        if n_ >= 5:
            lines.append(f"  {k}: {n_} games, {w / n_ * 100:.0f}% won, score {sc / n_:.3f}")
    try:
        lines = batch_report(matches) + [""] + lines
    except Exception as e:
        lines.append(f"(batch report failed: {e!r})")
    try:
        lines += plan_report()
    except Exception as e:
        lines.append(f"(plan report failed: {e!r})")
    with open(os.path.join(HERE, "report.txt"), "w") as fh:
        fh.write("\n".join(lines) + "\n")


# ---------------------------------------------------------------- results and judging
def tag(cfg):
    return f"a:{cfg['aim']}|m:{cfg['move']}|r:{cfg['rod']}|t:{cfg['tac']}|u:{cfg['tune']}"


def read_results():
    out = []
    if not os.path.exists(RESULTS):
        return out
    with open(RESULTS) as fh:
        for line in fh:
            p = line.strip().split(",")
            if len(p) != 5 or p[0] == "time":
                continue
            try:
                m = p[1]
                tm = int(p[0])
                if m == "none":  # older format: nothing learned in use
                    m = "a:none|m:none|r:none"
                if "|t:" not in m:
                    m += "|t:none"
                if "|u:" not in m:
                    m += "|u:none"
                out.append({"time": tm, "model": m, "won": None if p[2] == "" else int(p[2]), "landed": int(p[3]), "taken": int(p[4])})
            except ValueError:
                pass
    return out


def game_score(r):
    """0..1 per game: mostly how the hits went, partly the win."""
    hits = r["landed"] + r["taken"]
    trade = r["landed"] / hits if hits >= 2 else 0.5
    won = 0.5 if r["won"] is None else r["won"]
    return 0.7 * trade + 0.3 * won


def load_state():
    st = None
    if os.path.exists(STATE):
        try:
            with open(STATE) as fh:
                st = json.load(fh)
        except (OSError, ValueError):
            st = None
    if st is None or not isinstance(st.get("kept"), dict):  # new, or from the aim-only trainer: start the parts fresh
        old = st or {}
        st = {"kept": {p: "none" for p in PARTS}, "testing": None, "next_version": old.get("next_version", 1),
              "trained_at_matches": old.get("trained_at_matches", 0), "next_part": 0, "delay": 3,
              "history": old.get("history", []), "judge": JUDGE_VERSION}
    for p in PARTS:
        st["kept"].setdefault(p, "none")
    # never reuse a model's name (a lost or reset state.json would start counting from 1 again): the mod remembers
    # models by name, so a new model under an old name could be mistaken for the old one
    import re
    used = [int(m.group(1)) for f in glob.glob(os.path.join(MODELS, "*.json"))
            for m in [re.search(r"v(\d+)\.json$", f)] if m]
    st["next_version"] = max([st.get("next_version", 1)] + [u + 1 for u in used])
    if st.get("judge", 1) < JUDGE_VERSION:
        # the old judge kept parts on lucky streaks: start again from hand-written with the strict one
        log("stricter judging: starting again from hand-written play (the models stay saved)")
        st["history"].append({"part": "all", "model": tag(st["kept"]), "event": "reset for stricter judging",
                              "time": time.strftime("%Y-%m-%d %H:%M")})
        st["kept"] = dict(NONE)
        st["testing"] = None
        st["judge"] = JUDGE_VERSION
        st["kept_since"] = int(time.time())
    return st


def _plain(o):
    """numpy numbers / bools -> plain Python (json can't write numpy types)."""
    if hasattr(o, "item"):
        return o.item()
    raise TypeError(f"can't save {type(o).__name__}")


def save_state(st):
    tmp = STATE + ".tmp"
    with open(tmp, "w") as fh:
        json.dump(st, fh, indent=1, default=_plain)
    os.replace(tmp, STATE)


_state_click = [None]  # the learned click rhythm (sent to the mod in active.json)
_state_prior = ["none"]  # the latest "what winners do" prior (guides which options the tactics try)


def set_active(cfg, test=None):
    """The kept parts, the setup being tested, and the hand-written yardstick: the mod picks one at random for each
    match, so all of them meet the same kind of opponents at the same times of day."""
    tmp = ACTIVE + ".tmp"
    with open(tmp, "w") as fh:
        json.dump(dict(cfg, test=test, control=CONTROL_SHARE, explore=explore_share(),
                       prior=_state_prior[0], click=_state_click[0]), fh)
    os.replace(tmp, ACTIVE)


def count_matches():
    return len(glob.glob(os.path.join(REC, "match-*.csv")))


NONE = {p: "none" for p in PARTS}


def compare(a, b):
    """Mean difference a - b and how many standard errors that is."""
    a, b = np.array(a), np.array(b)
    diff = a.mean() - b.mean()
    se = np.sqrt(a.var(ddof=1) / len(a) + b.var(ddof=1) / len(b)) + 1e-9
    return diff, diff / se


def drift_check(st, results):
    """The kept setup must not fall below plain hand-written play over the same period: if it does, clearly, start
    over from hand-written (small lucky wins can pile up into a worse bot)."""
    if st["kept"] == NONE:
        return False
    since = st.get("kept_since", 0)
    k = [game_score(r) for r in results if r["model"] == tag(st["kept"]) and r["time"] >= since][-DRIFT_GAMES:]
    c = [game_score(r) for r in results if r["model"] == tag(NONE) and r["time"] >= since][-DRIFT_GAMES // 2:]
    if len(k) < DRIFT_GAMES // 2 or len(c) < 20:
        return False
    diff, z = compare(k, c)
    if z > DRIFT_Z:
        return False
    log(f"kept setup {tag(st['kept'])} is clearly worse than hand-written ({diff:+.3f}, {z:.1f} SE): back to hand-written")
    st["history"].append({"part": "all", "model": tag(st["kept"]), "event": "reset to hand-written",
                          "diff": round(float(diff), 4), "time": time.strftime("%Y-%m-%d %H:%M")})
    st["kept"] = dict(NONE)
    st["kept_since"] = int(time.time())
    # a model of another part being tested keeps its test (19:20: the reset threw away a tactics test 45 min in),
    # restarted against plain hand-written play; a tuning test is dropped (it was a change to the setup just reset)
    t = st["testing"]
    if t and t["part"] != "tune":
        t["since"] = int(time.time())
        cand = dict(st["kept"]); cand[t["part"]] = t["name"]
        log(f"  still testing {t['name']}, now against hand-written play")
        set_active(st["kept"], cand)
    else:
        st["testing"] = None
        set_active(st["kept"])
    save_state(st)
    return True


def step(st):
    results = read_results()
    if drift_check(st, results):
        return
    if st["testing"]:
        part, name = st["testing"]["part"], st["testing"]["name"]
        cand = dict(st["kept"]); cand[part] = name
        since = st["testing"].get("since", 0)
        # only games from the same stretch of time: the new setup and the kept one, picked at random per match
        c = [game_score(r) for r in results if r["model"] == tag(cand) and r["time"] >= since]
        b = [game_score(r) for r in results if r["model"] == tag(st["kept"]) and r["time"] >= since]
        ctl = [game_score(r) for r in results if r["model"] == tag(NONE) and r["time"] >= since]
        # stop early when it's already clearly losing: no point playing out a bad setup (it costs games and time)
        ez = compare(c, b)[1] if len(c) >= EARLY_GAMES and len(b) >= EARLY_GAMES else 0.0
        early_drop = ez <= EARLY_DROP_Z or ez >= EARLY_KEEP_Z
        if ez <= EARLY_DROP_Z:
            log(f"{part} {name} is clearly losing after {len(c)} games: stopping its test early")
        elif ez >= EARLY_KEEP_Z:
            log(f"{part} {name} is clearly winning after {len(c)} games: judging it early")
        if not early_drop and (len(c) < TEST_GAMES or len(b) < TEST_GAMES * 2 // 3):
            status(f"Testing {part} model {name}: {len(c)}/{TEST_GAMES} games with it, {len(b)} without it in the same time. Kept: {tag(st['kept'])}.")
            return
        mc, mb = float(np.mean(c)), float(np.mean(b))
        diff, z = compare(c, b)
        # keep only a clear improvement - not a lucky streak - and never anything below plain hand-written play
        keep = bool(z >= KEEP_Z and (len(ctl) < 15 or mc > float(np.mean(ctl))))
        # ...and it mustn't look clearly less human than the kept setup
        hc_mean = hb_mean = None
        try:
            hd = hn_.update(HERE, REC, read_match)
            ref = hn_.reference(hd)
            hc = hn_.scores_for(hd, ref, tag(cand), since)
            hb = hn_.scores_for(hd, ref, tag(st["kept"]), since)
            if len(hc) >= hn_.MIN_HUMAN and len(hb) >= hn_.MIN_HUMAN:
                hc_mean, hb_mean = float(np.mean(hc)), float(np.mean(hb))
                if keep and hc_mean < hb_mean - human_tol():
                    keep = False
                    log(f"{part} {name} wins more but looks less human ({hc_mean:.2f} vs {hb_mean:.2f}): not keeping it")
        except Exception as e:
            log(f"human-likeness check failed: {e!r}")
        # ...and it mustn't drift away from the clips' rod rhythm (rods a second, time on the rod). The other way round
        # too: a change that plays clearly closer to the clips is kept as long as it doesn't win clearly less - that's
        # how the bot keeps getting closer to the clips instead of only being held there
        try:
            ps = [r for r in read_plan_stats(100000) if r[0] >= since]
            rc = [r for r in ps if r[-1] == tag(cand).replace(",", ";")]
            rb = [r for r in ps if r[-1] == tag(st["kept"]).replace(",", ";")]
            if len(rc) >= 10 and len(rb) >= 10:
                gc, gb = rhythm_gap(rc, tag(cand), since), rhythm_gap(rb, tag(st["kept"]), since)
                if gc is not None and gb is not None:
                    if keep and gc > gb + 0.35:
                        keep = False
                        log(f"{part} {name} wins more but strays from the clip rod rhythm ({gc:.2f} vs {gb:.2f} off): not keeping it")
                    elif not keep and gc < gb - CLIP_CLOSER and z > CLIP_NOT_WORSE and (hc_mean is None or hb_mean is None or hc_mean >= hb_mean - hn_.HUMAN_TOL):
                        keep = True
                        log(f"{part} {name} plays closer to the clips ({gc:.2f} vs {gb:.2f} off) without winning less ({z:+.1f} SE): keeping it")
        except Exception as e:
            log(f"rod rhythm check failed: {e!r}")
        # ...and a third way in: rods land clearly more often, without winning less or straying from the clips
        try:
            if not keep and z > CLIP_NOT_WORSE:
                hc_, nc_ = rod_rate(tag(cand), since); hb_, nb_ = rod_rate(tag(st["kept"]), since)
                if nc_ >= 40 and nb_ >= 40 and hc_ / nc_ > hb_ / nb_ + ROD_BETTER:
                    keep = True
                    log(f"{part} {name}: rods land {hc_ / nc_ * 100:.0f}% vs {hb_ / nb_ * 100:.0f}% without winning less ({z:+.1f} SE): keeping it")
                    try:
                        ps = [r for r in read_plan_stats(100000) if r[0] >= since]
                        gc = rhythm_gap([r for r in ps if r[-1] == tag(cand).replace(",", ";")], tag(cand), since)
                        gb = rhythm_gap([r for r in ps if r[-1] == tag(st["kept"]).replace(",", ";")], tag(st["kept"]), since)
                        if gc is not None and gb is not None and gc > gb + 0.35:
                            keep = False
                            log(f"  ...but it strays from the clip rod rhythm ({gc:.2f} vs {gb:.2f} off): not keeping it")
                    except Exception:
                        pass
        except Exception as e:
            log(f"rod landing check failed: {e!r}")
        st["history"].append({"part": part, "model": name, "score": round(mc, 4), "vs": tag(st["kept"]),
                              "vs_score": round(mb, 4), "kept": keep, "z": round(float(z), 2), "time": time.strftime("%Y-%m-%d %H:%M"),
                              "human": hc_mean, "vs_human": hb_mean})
        if keep and part == "tune":
            ch = st["testing"].get("changed") or {}
            if len(ch) == 1:
                k, (a, b) = next(iter(ch.items()))
                st["tune_last_good"] = {"key": k, "dir": 1 if b > a else -1}
        if keep:
            log(f"{part} {name} scored {mc:.3f} vs {mb:.3f} without it ({z:+.1f} SE): clearly better, keeping it")
            st["kept"][part] = name
            st["kept_since"] = int(time.time())
        else:
            log(f"{part} {name} scored {mc:.3f} vs {mb:.3f} without it ({z:+.1f} SE): not clearly better, dropped")
            # one part of a tactics model can be good while the rest drags it down: try its parts on their own
            # before throwing it all away (the movement with its fighting skills, and the rod/sword choice)
            if part == "tac" and not st["testing"].get("heads_of"):
                st["tac_queue"] = [{"base": name, "heads": h, "label": lb} for lb, h in TAC_PARTS_TRY]
                log(f"  next: its parts on their own ({', '.join(lb for lb, _ in TAC_PARTS_TRY)})")
        st["testing"] = None
        set_active(st["kept"])
        save_state(st)
        status(f"{part} {name}: {'kept' if keep else 'dropped'} ({mc:.3f} with it vs {mb:.3f} without, same time). Using: {tag(st['kept'])}.")
        return

    n = count_matches()
    _state_prior[0] = st.get("prior", "none")
    if TRAIN_PARTS[st.get("next_part", 0) % len(TRAIN_PARTS)] == "tune" and n >= FIRST_MODEL_MATCHES:
        # timing changes need no training: try the next one straight away
        p, changed = propose_tune(st)
        st["next_part"] = (st.get("next_part", 0) + 1) % len(TRAIN_PARTS)
        if p is not None:
            v = st["next_version"]
            name = f"tune-v{v}"
            os.makedirs(MODELS, exist_ok=True)
            with open(os.path.join(MODELS, name + ".json"), "w") as fh:
                json.dump({"kind": "tune", "version": v, "params": p, "changed": changed}, fh)
            what = ", ".join(f"{k} {a}->{b}" for k, (a, b) in changed.items()) or "the starting timings (first-hit timing on)"
            log(f"trying timing {name}: {what}")
            st["next_version"] = v + 1
            st["testing"] = {"part": "tune", "name": name, "since": int(time.time()), "changed": changed}
            save_state(st)
            cand = dict(st["kept"]); cand["tune"] = name
            set_active(st["kept"], cand)
            status(f"Testing tune model {name}: 0/{TEST_GAMES} games played with it. Kept: {tag(st['kept'])}.")
        else:
            save_state(st)
        return
    if n >= 20 and n - st.get("report_at", 0) >= 20:
        try:
            loss_report(read_all(), results)
            st["report_at"] = n
            save_state(st)
        except Exception as e:
            log(f"report failed: {e!r}")
        # human-likeness report, and the click rhythm nudged toward humans'
        try:
            hd = hn_.update(HERE, REC, read_match)
            hs = hn_.report(HERE, hd, hn_.reference(hd))
            if hs is not None:
                log(f"human-likeness: {hs:.2f} (see human.txt)")
            c = hn_.calibrate_clicks(st.get("click"), hd, log)
            if c is not None and c != st.get("click"):
                st["click"] = c
                _state_click[0] = c
                test = None
                if st["testing"]:
                    test = dict(st["kept"]); test[st["testing"]["part"]] = st["testing"]["name"]
                set_active(st["kept"], test)
                save_state(st)
        except Exception as e:
            log(f"human-likeness failed: {e!r}")
    need = st["trained_at_matches"] + RETRAIN_EVERY if st["trained_at_matches"] > 0 else FIRST_MODEL_MATCHES
    if n < need:
        status(f"Recording: {n} matches so far, training again at {need}. Using: {tag(st['kept'])}.")
        return
    status(f"Training on {n} matches...")
    log(f"training on {n} matches")
    matches = read_all()
    # what winners do: refreshed every training round (it guides which options the tactics try)
    try:
        pv = st["next_version"]
        pm = train_prior(matches, pv, st.get("delay", 3))
        if pm is not None:
            with open(os.path.join(MODELS, f"prior-v{pv}.json"), "w") as fh:
                json.dump(pm, fh)
            st["prior"] = f"prior-v{pv}"
            _state_prior[0] = st["prior"]
            st["next_version"] = pv + 1
            log(f"learned what winners do from {pm['rows']} moments (prior-v{pv}): the tactics try those first")
    except Exception as e:
        log(f"prior failed: {e!r}")
    # the next part in turn that has enough material
    for k in range(len(TRAIN_PARTS)):
        part = TRAIN_PARTS[(st.get("next_part", 0) + k) % len(TRAIN_PARTS)]
        if part == "tune":
            continue
        v = st["next_version"]
        t0 = time.time()
        if part == "tac" and st.get("tac_queue"):
            q = st["tac_queue"].pop(0)
            try:
                with open(os.path.join(MODELS, q["base"] + ".json")) as fh:
                    m = json.load(fh)
                m["use_heads"] = q["heads"]
                name = f"tac-v{v}"
                with open(os.path.join(MODELS, name + ".json"), "w") as fh:
                    json.dump(m, fh)
                log(f"testing only the {q['label']} of {q['base']} (as {name})")
                st["next_version"] = v + 1
                st["next_part"] = (TRAIN_PARTS.index(part) + 1) % len(TRAIN_PARTS)
                st["trained_at_matches"] = n
                st["testing"] = {"part": part, "name": name, "since": int(time.time()), "heads_of": q["base"]}
                save_state(st)
                cand = dict(st["kept"]); cand[part] = name
                set_active(st["kept"], cand)
                status(f"Testing the {q['label']} of {q['base']} ({name}): 0/{TEST_GAMES} games. Kept: {tag(st['kept'])}.")
                return
            except Exception as e:
                log(f"  couldn't make the part model: {e!r}")
        if part == "tac":
            model, why = train_tac(matches, v)
        else:
            st["delay"] = pick_delay(matches)
            model, why = train_part(part, matches, v, st["delay"])
        if model is None:
            log("  " + why)
            continue
        name = f"{part}-v{v}"
        os.makedirs(MODELS, exist_ok=True)
        with open(os.path.join(MODELS, name + ".json"), "w") as fh:
            json.dump(model, fh)
        off = model.get("offline") if part == "tac" else None
        if off is not None:
            hs = ", ".join(f"{h} {v['est']:+.2f} ({v['n_follow']}/{v['n_other']})" for h, v in off.get("heads", {}).items())
            if "est" not in off or off["est"] < OFFLINE_MIN_EST:
                log(f"trained {name}: offline check on unseen games says following it scores "
                    f"{off.get('est', float('nan')):+.2f} ({hs or 'too few moments'}) - not worth live games, skipping it")
                st["next_version"] = v + 1
                st["next_part"] = (TRAIN_PARTS.index(part) + 1) % len(TRAIN_PARTS)
                st["trained_at_matches"] = n
                save_state(st)
                status(f"{name} failed the offline check; waiting for more games. Using: {tag(st['kept'])}.")
                return
            log(f"  offline check: following it scores {off['est']:+.2f} on unseen games ({hs})")
        if part == "tac":
            log(f"trained {name} ({model['rows']} fight decisions, {time.time() - t0:.0f} s); testing it")
            names = {"move": ["bot's own fighting", "push", "push+left", "push+right", "hold+left", "hold+right", "back off",
                              "back off+left", "back off+right", "stand still"],
                     "hit": ["keep pressing", "W-tap", "S-tap", "block-hit", "long W-tap"],
                     "jump": ["stay grounded", "jump in", "jump-reset"], "click": ["attack", "hold fire"],
                     "item": ["sword only", "rod", "bow"]}
            for hn, pr in model["prefs"].items():
                log("  best " + hn + ": " + ", ".join(f"{(names[hn][i] if i < len(names[hn]) else f'option {i}')} {p * 100:.0f}%" for i, p in enumerate(pr)))
        else:
            log(f"trained {name} (reaction delay {st['delay']} ticks, {model['rows']} ticks, {time.time() - t0:.0f} s); testing it")
        st["next_version"] = v + 1
        st["next_part"] = (TRAIN_PARTS.index(part) + 1) % len(TRAIN_PARTS)
        st["trained_at_matches"] = n
        st["testing"] = {"part": part, "name": name, "since": int(time.time())}
        save_state(st)
        cand = dict(st["kept"]); cand[part] = name
        set_active(st["kept"], cand)
        status(f"Testing {part} model {name}: 0/{TEST_GAMES} games played with it. Kept: {tag(st['kept'])}.")
        return
    st["trained_at_matches"] = n - RETRAIN_EVERY + 10  # look again after 10 more
    save_state(st)


def main():
    lock = socket.socket()  # only one trainer at a time
    try:
        lock.bind(("127.0.0.1", 47613))
    except OSError:
        print("The trainer is already running.")
        return
    os.makedirs(REC, exist_ok=True)
    os.makedirs(MODELS, exist_ok=True)
    load_clip_profile()
    try:
        import torch
        log("trainer started, training on " + ("the GPU (" + torch.cuda.get_device_name(0) + ")" if torch.cuda.is_available() else "the CPU (no CUDA GPU found)"))
    except ImportError:
        log("PyTorch isn't installed: run setup_trainer.bat first")
        status("PyTorch isn't installed: run setup_trainer.bat first.")
        return
    st = load_state()
    save_state(st)
    _state_prior[0] = st.get("prior", "none")
    _state_click[0] = st.get("click")
    if not os.path.exists(SETTINGS):
        with open(SETTINGS, "w") as fh:
            json.dump({"learn_from": "winners", "explore_share": 0.3}, fh, indent=1)
    test = None
    if st["testing"]:
        test = dict(st["kept"]); test[st["testing"]["part"]] = st["testing"]["name"]
    set_active(st["kept"], test)
    once = "--once" in sys.argv
    # a new mod version installs a new trainer.py while this one keeps running the old code (17:19: the old code kept
    # crashing for hours after the fix was installed): restart ourselves when any of our .py files change
    def stamp():
        return sorted((f, os.path.getmtime(f)) for f in glob.glob(os.path.join(HERE, "*.py")))
    started = stamp()
    while True:
        if stamp() != started:
            log("a new trainer version was installed - restarting to use it")
            lock.close()
            os.execv(sys.executable, [sys.executable] + sys.argv)
        try:
            step(st)
        except Exception as e:  # keep going: a bad file shouldn't stop the learning
            import traceback
            log(f"error: {e!r}\n{traceback.format_exc()}")
        if once:
            break
        time.sleep(30)


if __name__ == "__main__":
    main()
