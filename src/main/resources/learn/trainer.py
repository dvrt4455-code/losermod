"""
losermod trainer: learns how real players aim from the matches the bot records, and keeps a new model only if
the bot does at least as well with it as with the one before.

Runs on its own next to Minecraft (the mod starts it, or run start_trainer.bat). Every 30 s it:
  1. checks the model being tested: after enough games with it, keeps it or switches back to the previous one;
  2. when nothing is being tested and enough new matches came in, trains a new model on everything recorded so far
     and hands it to the mod to test (active.json).

Files (all in this folder):
  recordings/match-*.csv   one per match, written by the mod
  results.csv              one line per match: model used, won, hits landed / taken
  models/vN.json           the trained models
  active.json              which model the mod uses ({"model": "v3"} or {"model": "none"} = the hand-written aim)
  state.json               the trainer's bookkeeping (kept model, model being tested, history)
  status.txt               what the trainer is doing, in plain words
"""
import glob
import json
import math
import os
import random
import socket
import sys
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
REC = os.path.join(HERE, "recordings")
MODELS = os.path.join(HERE, "models")
STATE = os.path.join(HERE, "state.json")
ACTIVE = os.path.join(HERE, "active.json")
RESULTS = os.path.join(HERE, "results.csv")
STATUS = os.path.join(HERE, "status.txt")

FIRST_MODEL_MATCHES = 50      # matches recorded before the first model
RETRAIN_EVERY = 40            # new matches before training again
TEST_GAMES = 30               # games a new model plays before it's judged
BASELINE_GAMES = 60           # recent games of the kept model it's compared with
MIN_ROWS = 8000               # usable ticks needed to train
N_FEATURES = 18
SNAP_COLS = ["x", "y", "z", "yaw", "pitch", "ground", "hurt", "swing", "sprint", "sneak", "block"]


def log(msg):
    line = time.strftime("%H:%M:%S ") + msg
    print(line, flush=True)


def status(msg):
    try:
        with open(STATUS, "w") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S\n") + msg + "\n")
    except OSError:
        pass


# ---------------------------------------------------------------- features (keep identical to Learn.kt)
def wrap(a):
    v = np.mod(np.asarray(a, dtype=np.float64), 360.0)
    v = np.where(v >= 180.0, v - 360.0, v)
    return v


def features(s, t, since):
    """s, t: dicts of arrays, each column shaped (n, 5): [:,0] = now, [:,1] = a tick ago, ...
    since: (n,) ticks since the subject last started a swing. Returns (n, 18)."""
    ex, ey, ez = s["x"][:, 0], s["y"][:, 0] + 1.62, s["z"][:, 0]
    dx, dz = t["x"][:, 0] - ex, t["z"][:, 0] - ez
    dy = t["y"][:, 0] + 1.2 - ey
    h = np.maximum(np.sqrt(dx * dx + dz * dz), 1e-6)
    yaw_to = np.degrees(np.arctan2(dz, dx)) - 90.0
    pitch_to = -np.degrees(np.arctan2(dy, h))
    f = np.zeros((len(ex), N_FEATURES))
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
    f[:, 17] = np.clip(since, 0, 20) / 20.0
    return f


# ---------------------------------------------------------------- reading the recordings
def read_match(path):
    rows, result, header = [], None, None
    with open(path) as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            if line.startswith("#result,"):
                result = line.split(",", 1)[1]
                continue
            if line.startswith("#"):
                continue
            if line.startswith("tick,"):
                header = line.split(",")
                continue
            try:
                rows.append([float(v) for v in line.split(",")])
            except ValueError:
                pass
    if header is None or len(rows) < 20:
        return None
    a = np.array([r for r in rows if len(r) == len(header)])
    if len(a) < 20:
        return None
    cols = {name: a[:, i] for i, name in enumerate(header)}
    return cols, result


def match_samples(cols, result, delay=0):
    """Training rows from one match: the human (h_*) is the subject, the bot (b_*) the one they fight.

    delay: the human reacts to where they SAW the bot - on their screen the bot is a few ticks behind (their ping,
    plus their reaction time). Copying them against the bot's real position teaches "aim lags behind the target":
    so they're paired with the bot as it was `delay` ticks earlier (the trainer finds the delay that explains them best).
    """
    tick = cols["tick"]
    n = len(tick)
    # windows t-4-delay .. t+2 must be consecutive ticks
    idx = np.arange(4 + delay, n - 2)
    ok = np.ones(len(idx), dtype=bool)
    for k in range(-4 - delay, 2):
        ok &= (tick[idx + k + 1] - tick[idx + k]) == 1
    idx = idx[ok]
    if len(idx) == 0:
        return None

    def hist(prefix, back=0):
        return {c: np.stack([cols[prefix + c][idx - back - k] for k in range(5)], axis=1) for c in SNAP_COLS}

    s, t = hist("h_"), hist("b_", delay)
    # ticks since the human's last swing
    since_all = np.zeros(n)
    last = -100
    for i in range(n):
        if cols["h_swing"][i] > 0.5:
            last = tick[i]
        since_all[i] = tick[i] - last
    f = features(s, t, since_all[idx])
    # what they did next: the turn over the next two ticks (averaged: look updates arrive in bursts)
    yaw, pitch = cols["h_yaw"], cols["h_pitch"]
    dyaw = wrap(yaw[idx + 2] - yaw[idx]) / 2.0
    dpitch = (pitch[idx + 2] - pitch[idx]) / 2.0
    y = np.stack([dyaw / 10.0, dpitch / 10.0], axis=1)

    # weights: more from players who won (the match, and the exchange around this moment)
    base = {"human": 1.5, "bot": 0.7}.get(result, 1.0)
    dist = np.sqrt((cols["h_x"] - cols["b_x"]) ** 2 + (cols["h_z"] - cols["b_z"]) ** 2)
    rise_b = np.r_[0, (np.diff(cols["b_hurt"]) > 0) & (dist[1:] < 6)].astype(float)  # human landed a hit
    rise_h = np.r_[0, (np.diff(cols["h_hurt"]) > 0) & (dist[1:] < 6)].astype(float)  # human got hit
    k = np.ones(81)
    trade = np.convolve(rise_b, k, "same") - np.convolve(rise_h, k, "same")
    w = base * np.exp(0.25 * np.clip(trade[idx], -4, 4))

    keep = (f[:, 2] * 6.0 < 6.0) & (np.abs(f[:, 0] * 30.0) < 100.0) & (np.abs(dyaw) < 60) & (np.abs(dpitch) < 40)
    raw = (s, t, since_all[idx])
    return f[keep], y[keep], w[keep], raw, np.where(keep)[0]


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


def load_all(matches=None, delay=0):
    if matches is None:
        matches = read_all()
    X, Y, W, raws = [], [], [], []
    for m in matches:
        r = match_samples(*m, delay=delay)
        if r is None or len(r[0]) == 0:
            continue
        X.append(r[0]); Y.append(r[1]); W.append(r[2]); raws.append((r[3], r[4]))
    if not X:
        return None
    return X, Y, W, raws


# ---------------------------------------------------------------- training
def train(X, Y, W, raws, version, hidden, max_epochs=200, export=True):
    import torch
    dev = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    torch.manual_seed(version)
    np.random.seed(version)
    # hold out ~10% of the matches to know when to stop
    order = np.random.permutation(len(X))
    n_val = max(1, len(X) // 10)
    val_m, tr_m = order[:n_val], order[n_val:]
    xt = np.concatenate([X[i] for i in tr_m]); yt = np.concatenate([Y[i] for i in tr_m]); wt = np.concatenate([W[i] for i in tr_m])
    xv = np.concatenate([X[i] for i in val_m]); yv = np.concatenate([Y[i] for i in val_m]); wv = np.concatenate([W[i] for i in val_m])
    mean = xt.mean(0)
    std = xt.std(0) + 1e-3
    T = lambda a: torch.tensor(a, dtype=torch.float32, device=dev)
    xt_, yt_, wt_ = T((xt - mean) / std), T(yt), T(wt)
    xv_, yv_, wv_ = T((xv - mean) / std), T(yv), T(wv)
    net = torch.nn.Sequential(
        torch.nn.Linear(N_FEATURES, hidden), torch.nn.ReLU(),
        torch.nn.Linear(hidden, hidden), torch.nn.ReLU(),
        torch.nn.Linear(hidden, 4)).to(dev)
    opt = torch.optim.Adam(net.parameters(), lr=1e-3)

    def nll(out, y, w):
        mu, logstd = out[:, :2], out[:, 2:].clamp(-5, 2)
        l = (0.5 * ((y - mu) / logstd.exp()) ** 2 + logstd).sum(1)
        return (l * w).sum() / w.sum()

    best, best_state, bad = 1e9, None, 0
    bs = 4096
    for epoch in range(max_epochs):
        net.train()
        perm = torch.randperm(len(xt_), device=dev)
        for i in range(0, len(perm), bs):
            b = perm[i:i + bs]
            opt.zero_grad()
            loss = nll(net(xt_[b]), yt_[b], wt_[b])
            loss.backward()
            opt.step()
        net.eval()
        with torch.no_grad():
            v = nll(net(xv_), yv_, wv_).item()
        if v < best - 1e-4:
            best, bad = v, 0
            best_state = {k: x.detach().clone() for k, x in net.state_dict().items()}
        else:
            bad += 1
            if bad >= 8:
                break
    net.load_state_dict(best_state)
    if not export:
        return best
    net = net.cpu().eval()
    lin = [m for m in net if isinstance(m, torch.nn.Linear)]
    layers = [{"w": m.weight.detach().numpy().astype(float).tolist(), "b": m.bias.detach().numpy().astype(float).tolist()} for m in lin]

    def run(f):
        with torch.no_grad():
            return net(torch.tensor((f - mean) / std, dtype=torch.float32)).numpy()

    # test cases the mod checks on load: raw situations -> features -> outputs
    tests = []
    for _ in range(6):
        mi = random.randrange(len(raws))
        (s, t, since), kept = raws[mi]
        if len(kept) == 0:
            continue
        j = int(random.choice(kept))
        snap = lambda d: [[float(d[c][j, k]) for c in ["x", "y", "z", "yaw", "pitch", "ground", "hurt"]] for k in range(5)]
        one_s = {c: s[c][j:j + 1] for c in SNAP_COLS}
        one_t = {c: t[c][j:j + 1] for c in SNAP_COLS}
        f = features(one_s, one_t, since[j:j + 1])[0]
        tests.append({"s": snap(s), "t": snap(t), "since": int(since[j]), "f": f.tolist(), "out": run(f[None])[0].astype(float).tolist()})
    return {"version": version, "hidden": hidden, "rows": int(len(xt)), "val_loss": best,
            "mean": mean.astype(float).tolist(), "std": std.astype(float).tolist(), "layers": layers, "tests": tests}


# ---------------------------------------------------------------- results and judging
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
                out.append({"model": p[1], "won": None if p[2] == "" else int(p[2]), "landed": int(p[3]), "taken": int(p[4])})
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
    if os.path.exists(STATE):
        try:
            with open(STATE) as fh:
                return json.load(fh)
        except (OSError, ValueError):
            pass
    return {"kept": "none", "testing": None, "next_version": 1, "trained_at_matches": 0, "history": []}


def save_state(st):
    with open(STATE, "w") as fh:
        json.dump(st, fh, indent=1)


def set_active(name):
    tmp = ACTIVE + ".tmp"
    with open(tmp, "w") as fh:
        json.dump({"model": name}, fh)
    os.replace(tmp, ACTIVE)


def count_matches():
    return len(glob.glob(os.path.join(REC, "match-*.csv")))


def step(st):
    results = read_results()
    if st["testing"]:
        cand = st["testing"]
        c = [game_score(r) for r in results if r["model"] == cand]
        if len(c) < TEST_GAMES:
            status(f"Testing model {cand}: {len(c)}/{TEST_GAMES} games played with it. Kept model: {st['kept']}.")
            return
        b = [game_score(r) for r in results if r["model"] == st["kept"]][-BASELINE_GAMES:]
        mc, mb = float(np.mean(c)), (float(np.mean(b)) if b else 0.0)
        keep = (not b) or mc >= mb
        st["history"].append({"model": cand, "score": round(mc, 4), "vs": st["kept"], "vs_score": round(mb, 4),
                              "kept": keep, "time": time.strftime("%Y-%m-%d %H:%M")})
        if keep:
            log(f"{cand} scored {mc:.3f} vs {st['kept']} {mb:.3f}: keeping {cand}")
            st["kept"] = cand
        else:
            log(f"{cand} scored {mc:.3f} vs {st['kept']} {mb:.3f}: worse, switching back to {st['kept']}")
        st["testing"] = None
        set_active(st["kept"])
        save_state(st)
        return

    n = count_matches()
    need = st["trained_at_matches"] + RETRAIN_EVERY if st["trained_at_matches"] > 0 else FIRST_MODEL_MATCHES
    if n < need:
        status(f"Recording: {n} matches so far, training again at {need}. Using: {st['kept']}.")
        return
    status(f"Training a new model on {n} matches...")
    log(f"training on {n} matches")
    matches = read_all()
    # how far behind does each player see us? try a few delays, keep the one that explains their aim best
    delay, best = 0, None
    for d in (0, 2, 3, 4, 5, 6, 8):
        dd = load_all(matches, d)
        if dd is None or sum(len(x) for x in dd[0]) < MIN_ROWS:
            continue
        v_loss = train(*dd, version=999, hidden=64, max_epochs=25, export=False)
        log(f"  reaction delay {d} ticks: fit {v_loss:.3f}")
        if best is None or v_loss < best:
            best, delay = v_loss, d
    data = load_all(matches, delay)
    if data is None or sum(len(x) for x in data[0]) < MIN_ROWS:
        rows = 0 if data is None else sum(len(x) for x in data[0])
        log(f"not enough close-range fighting yet ({rows} ticks, need {MIN_ROWS})")
        st["trained_at_matches"] = n - RETRAIN_EVERY + 10  # look again after 10 more
        save_state(st)
        return
    v = st["next_version"]
    hidden = [128, 256][v % 2]
    t0 = time.time()
    model = train(*data, version=v, hidden=hidden)
    model["delay"] = delay
    name = f"v{v}"
    os.makedirs(MODELS, exist_ok=True)
    with open(os.path.join(MODELS, name + ".json"), "w") as fh:
        json.dump(model, fh)
    log(f"trained {name} (reaction delay {delay} ticks, {model['rows']} ticks, {hidden} wide, {time.time() - t0:.0f} s, val loss {model['val_loss']:.3f}); testing it")
    st["next_version"] = v + 1
    st["trained_at_matches"] = n
    st["testing"] = name
    save_state(st)
    set_active(name)
    status(f"Testing model {name}: 0/{TEST_GAMES} games played with it. Kept model: {st['kept']}.")


def main():
    # only one trainer at a time (the mod may start one while you start another)
    lock = socket.socket()
    try:
        lock.bind(("127.0.0.1", 47613))
    except OSError:
        print("The trainer is already running.")
        return
    os.makedirs(REC, exist_ok=True)
    os.makedirs(MODELS, exist_ok=True)
    try:
        import torch
        log("trainer started, training on " + ("the GPU (" + torch.cuda.get_device_name(0) + ")" if torch.cuda.is_available() else "the CPU (no CUDA GPU found)"))
    except ImportError:
        log("PyTorch isn't installed: run setup_trainer.bat first")
        status("PyTorch isn't installed: run setup_trainer.bat first.")
        return
    st = load_state()
    if not os.path.exists(ACTIVE):
        set_active(st["kept"] if not st["testing"] else st["testing"])
    once = "--once" in sys.argv
    while True:
        try:
            step(st)
        except Exception as e:  # keep going: a bad file shouldn't stop the learning
            log(f"error: {e!r}")
        if once:
            break
        time.sleep(30)


if __name__ == "__main__":
    main()
