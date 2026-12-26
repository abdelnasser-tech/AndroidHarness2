#!/usr/bin/env python3
"""Cliff-vs-smooth decay analysis for AH2 keepalive telemetry rows.

Reads pasted cache-report identity strings and/or HarnessCache log
lines on stdin (or files named on argv) and answers the one question
keepalive economics hinges on: is provider eviction a resettable
inactivity TTL (sharp cliff in hit% at some idle gap -> ping just
under it) or pressure-only (smooth decay -> keepalive loses money,
turn it off)?

Rows understood:
  ping log row   event=ping idleSinceLastTouchMin=N prefixTokens=N
                 cachedTokens=N ... hitPercent=H costUsd=C
                 phase=dense|ladder|protect scheduledGapMin=N
                 actualGapMin=N repopulated=0|1 repopulations=N
                 forwardSpentUsd=C capFraction=F
  stop log row   event=stop ... same fields, stopReason=<token>
                 (context only; phase at stop time, last ping's
                 gaps/repopulated repeated)
  return row     telemetryEvent=return;idleSinceLastTouchMin=N;
                 keepalivePings=N;keepaliveLastAgeMin=N;
                 keepalivePhase=...;keepaliveScheduledGapMin=N;
                 keepaliveActualGapMin=N;keepaliveRepopulated=0|1;
                 keepaliveRepopulations=N;keepaliveForwardSpentUsd=C;
                 keepaliveCapFraction=F;divergenceClass=appendOnly;...
                 plus cached/input tokens when the report line
                 carries them (cachedTokens=/prefixTokens= or
                 "X of Y cached"). Diagnostic fields are a snapshot
                 read at return time, not phase-at-send.

Phase handling: ping rows carry phase-at-send, so the evicting
ping that triggers protection logs dense|ladder with
repopulated=1 and stays in the cliff fit -- it is the eviction
observation. phase=protect rows are excluded from buckets/fit:
they guard an already-repopulated prefix at tight spacing after
a known eviction, so their short gaps and near-full hits do not
measure the natural eviction curve. Repopulation total and
scheduler lateness (actualGapMin - scheduledGapMin) count ping
rows only; stop/return rows repeat the last ping and would
double-count.

Effective gap: a return row's idleSinceLastTouchMin counts from the
last MAIN request, not the last ping touch, so when pings ran the
gap the prefix actually had to survive is
min(idleSinceLastTouchMin, keepaliveLastAgeMin). Ping rows already
count from the last touch. Return rows whose divergenceClass is
present and not appendOnly are excluded: a changed prefix misses
for local reasons, not eviction, and would fake a cliff.

Verdict needs ~30-50 gaps; below that it prints INSUFFICIENT and
the bucket table only. Stdlib only.
"""
import math
import re
import sys

FIELD = re.compile(r"([A-Za-z][A-Za-z0-9]*)=([A-Za-z0-9._%+-]+)")
CACHED_OF = re.compile(r"([\d,]+)\s+of\s+([\d,]+)\s+(?:headline\s+)?(?:input\s+)?tokens?\s+cached", re.I)


PHASES = ("dense", "ladder", "protect")


def _int_field(f, *names):
    for name in names:
        if name in f:
            try:
                return int(float(f[name]))
            except ValueError:
                return None
    return None


def _float_field(f, *names):
    for name in names:
        if name in f:
            try:
                return float(f[name])
            except ValueError:
                return None
    return None


def _gap_field(f, *names):
    # Diagnostic gaps are -1 before any ping; that is "none", not a gap.
    v = _int_field(f, *names)
    return v if v is not None and v >= 0 else None


def parse_rows(text):
    rows = []
    for line in text.splitlines():
        f = dict(FIELD.findall(line))
        event = f.get("event") or f.get("telemetryEvent")
        if event not in ("ping", "return", "stop"):
            continue
        try:
            gap = int(float(f.get("idleSinceLastTouchMin", f.get("idleGapMin", -1))))
        except ValueError:
            continue
        if gap < 0:
            continue
        if event == "return":
            div = f.get("divergenceClass")
            if div and div != "appendOnly":
                continue
            pings = int(f.get("keepalivePings", 0) or 0)
            last_age = int(f.get("keepaliveLastAgeMin", -1) or -1)
            if pings > 0 and 0 <= last_age < gap:
                gap = last_age
        hit = None
        if "hitPercent" in f:
            hit = float(f["hitPercent"])
        elif "ratio" in f:
            hit = float(f["ratio"].rstrip("%"))
        elif "cachedTokens" in f and "prefixTokens" in f and int(f["prefixTokens"]) > 0:
            hit = 100.0 * int(f["cachedTokens"]) / int(f["prefixTokens"])
        else:
            m = CACHED_OF.search(line)
            if m and int(m.group(2).replace(",", "")) > 0:
                hit = 100.0 * int(m.group(1).replace(",", "")) / int(m.group(2).replace(",", ""))
        phase = f.get("phase") or f.get("keepalivePhase")
        extra = {
            "phase": phase if phase in PHASES else None,
            "scheduled_gap": _gap_field(f, "scheduledGapMin", "keepaliveScheduledGapMin"),
            "actual_gap": _gap_field(f, "actualGapMin", "keepaliveActualGapMin"),
            "repopulated": _int_field(f, "repopulated", "keepaliveRepopulated"),
            "repopulations": _int_field(f, "repopulations", "keepaliveRepopulations"),
            "forward_spent_usd": _float_field(f, "forwardSpentUsd", "keepaliveForwardSpentUsd"),
            "cap_fraction": _float_field(f, "capFraction", "keepaliveCapFraction"),
        }
        if event == "stop":
            rows.append({"event": event, "gap": gap, "hit": hit,
                         "stop": f.get("stopReason", "none"), **extra})
        elif hit is not None:
            rows.append({"event": event, "gap": gap, "hit": min(max(hit, 0.0), 100.0),
                         "app_changed": f.get("appVersionChanged") == "1", **extra})
    return rows


def fit_points(rows):
    """(gap, hit) points for buckets/cliff fit: usable ping/return
    rows except phase=protect. A repopulated=1 dense/ladder row is
    kept -- exclusion is by phase-at-send, never by the flag."""
    return [(r["gap"], r["hit"]) for r in rows
            if r["event"] in ("ping", "return") and r.get("phase") != "protect"]


def phase_counts(rows):
    from collections import Counter
    return Counter(r["phase"] for r in rows if r.get("phase") in PHASES)


def repopulation_total(rows):
    """Ping rows only: stop/return rows repeat the last ping."""
    return sum(1 for r in rows
               if r["event"] == "ping" and r.get("repopulated") == 1)


def lateness(rows):
    """(n, mean, max) scheduler lateness in minutes, ping rows with
    both gaps; early pings count as 0 late, not negative."""
    late = [max(0, r["actual_gap"] - r["scheduled_gap"]) for r in rows
            if r["event"] == "ping"
            and r.get("scheduled_gap") is not None
            and r.get("actual_gap") is not None]
    if not late:
        return (0, None, None)
    return (len(late), sum(late) / len(late), max(late))


def sse(points, predict):
    return sum((y - predict(x)) ** 2 for x, y in points)


def analyze(points):
    """points: [(gap_min, hit_pct)]. Returns verdict dict."""
    n = len(points)
    mean_y = sum(y for _, y in points) / n
    total = sse(points, lambda x: mean_y)
    # Linear (smooth) fit.
    mx = sum(x for x, _ in points) / n
    denom = sum((x - mx) ** 2 for x, _ in points)
    slope = (sum((x - mx) * (y - mean_y) for x, y in points) / denom) if denom else 0.0
    linear_sse = sse(points, lambda x: mean_y + slope * (x - mx))
    # Step (cliff) fit: best threshold, two means.
    gaps = sorted({x for x, _ in points})
    best = None
    for t in gaps:
        lo = [y for x, y in points if x < t]
        hi = [y for x, y in points if x >= t]
        if len(lo) < 3 or len(hi) < 3:
            continue
        mlo, mhi = sum(lo) / len(lo), sum(hi) / len(hi)
        err = sse([(x, y) for x, y in points if x < t], lambda x, m=mlo: m) + \
            sse([(x, y) for x, y in points if x >= t], lambda x, m=mhi: m)
        if best is None or err < best[0]:
            best = (err, t, mlo, mhi)
    out = {"n": n, "slope_per_hour": slope * 60,
           "linear_r2": 1 - linear_sse / total if total else 0.0}
    if best:
        err, t, mlo, mhi = best
        out.update(cliff_at=t, hit_below=mlo, hit_above=mhi,
                   cliff_r2=1 - err / total if total else 0.0)
    if n < 30:
        out["verdict"] = "INSUFFICIENT"
    elif best and mlo - mhi >= 40 and out["cliff_r2"] >= out["linear_r2"] + 0.15:
        out["verdict"] = "CLIFF (resettable TTL)"
    elif slope < 0 and out["linear_r2"] >= 0.3:
        out["verdict"] = "SMOOTH DECAY (pressure-only)"
    elif mean_y >= 95:
        out["verdict"] = "NO EVICTION OBSERVED"
    else:
        out["verdict"] = "INCONCLUSIVE"
    return out


def report(rows):
    usable = [r for r in rows if r["event"] in ("ping", "return")]
    pts = fit_points(rows)
    stops = [r for r in rows if r["event"] == "stop"]
    print(f"usable gap rows: {len(usable)}  fit rows: {len(pts)} "
          f"(phase=protect excluded: {len(usable) - len(pts)})  "
          f"stop rows: {len(stops)}")
    counts = phase_counts(rows)
    if counts:
        print("  phases (all rows): " +
              " ".join(f"{ph}={counts.get(ph, 0)}" for ph in PHASES))
    print(f"  repopulations (ping rows repopulated=1): {repopulation_total(rows)}")
    n_late, mean_late, max_late = lateness(rows)
    if n_late:
        print(f"  lateness actual-scheduled (ping rows): n={n_late} "
              f"mean={mean_late:.1f}m max={max_late}m")
    buckets = [(0, 30), (30, 60), (60, 120), (120, 240), (240, 480), (480, 10**9)]
    for lo, hi in buckets:
        ys = [y for x, y in pts if lo <= x < hi]
        if ys:
            label = f"{lo}-{hi if hi < 10**9 else '+'}m"
            print(f"  gap {label:>9}: n={len(ys):3d} meanHit={sum(ys)/len(ys):6.1f}% "
                  f"fullHit(>=95%)={sum(1 for y in ys if y >= 95)}/{len(ys)}")
    if stops:
        from collections import Counter
        print("  stops:", dict(Counter(r["stop"] for r in stops)))
    if not pts:
        print("verdict: INSUFFICIENT (no usable rows)")
        return
    a = analyze(pts)
    print(f"linear fit: slope {a['slope_per_hour']:.1f} hit-points/hour, R2={a['linear_r2']:.2f}")
    if "cliff_at" in a:
        print(f"step fit:   cliff at {a['cliff_at']}m, hit {a['hit_below']:.1f}% below / "
              f"{a['hit_above']:.1f}% above, R2={a['cliff_r2']:.2f}")
    print(f"verdict: {a['verdict']}")
    if a["verdict"].startswith("CLIFF"):
        print(f"action: keep spacing just under {a['cliff_at']}m; "
              "the dense 15m cadence only pays if the cliff is beyond ~15m, "
              "and ladder rungs past it are protect-backed probes, not coverage.")
    elif a["verdict"].startswith("SMOOTH"):
        print("action: keepalive cannot reset pressure eviction; expected value "
              "is negative — turn keepalive off and re-measure returns.")
    elif a["verdict"] == "INSUFFICIENT":
        print(f"action: collect {30 - a['n']} more gaps (30-50 total) before deciding.")


def self_test():
    cliff = [(g, 100.0 if g < 180 else 2.0) for g in range(10, 400, 10)]
    smooth = [(g, max(0.0, 100.0 - g / 4.0)) for g in range(10, 400, 10)]
    assert analyze(cliff)["verdict"].startswith("CLIFF"), analyze(cliff)
    assert analyze(cliff)["cliff_at"] == 180
    assert analyze(smooth)["verdict"].startswith("SMOOTH"), analyze(smooth)
    assert analyze(cliff[:10])["verdict"] == "INSUFFICIENT"
    rows = parse_rows(
        "event=ping idleSinceLastTouchMin=30 prefixTokens=400000 cachedTokens=399000 "
        "outputTokens=1 intervalMin=30 appVersionChanged=0 hitPercent=99.8 costUsd=0.000800 stopReason=none\n"
        "telemetryEvent=return;idleSinceLastTouchMin=300;keepalivePings=8;"
        "keepaliveLastAgeMin=25;divergenceClass=appendOnly;appVersionChanged=1 "
        "0 of 456460 tokens cached\n"
        "telemetryEvent=return;idleSinceLastTouchMin=300;divergenceClass=toolsChanged "
        "0 of 456460 tokens cached\n"
        "event=stop idleSinceLastTouchMin=187 prefixTokens=456460 cachedTokens=0 "
        "outputTokens=0 intervalMin=30 appVersionChanged=1 stopReason=cacheHadEvictedPingRepopulatedIt\n")
    assert rows[0]["gap"] == 30 and abs(rows[0]["hit"] - 99.8) < 1e-9, rows
    assert rows[1]["gap"] == 25, rows  # effective gap = last ping touch
    assert len(rows) == 3, rows  # toolsChanged return excluded
    assert rows[0]["phase"] is None and rows[0]["repopulated"] is None, rows
    assert fit_points(rows) == [(30, 99.8), (25, 0.0)], rows  # legacy rows fit

    # Phase fields: evicting dense ping (repopulated=1) stays in the
    # fit; the protect ping after it is excluded; stop/return rows
    # repeat last-ping state and must not double-count repopulations
    # or lateness.
    rows = parse_rows(
        "event=ping idleSinceLastTouchMin=17 prefixTokens=400000 cachedTokens=399000 "
        "intervalMin=15 hitPercent=99.8 phase=dense scheduledGapMin=15 actualGapMin=17 "
        "repopulated=0 repopulations=0 forwardSpentUsd=0.000800 capFraction=0.250 stopReason=none\n"
        "event=ping idleSinceLastTouchMin=47 prefixTokens=400000 cachedTokens=0 "
        "intervalMin=15 hitPercent=0.0 phase=ladder scheduledGapMin=45 actualGapMin=47 "
        "repopulated=1 repopulations=1 forwardSpentUsd=0.000000 capFraction=0.400 stopReason=none\n"
        "event=ping idleSinceLastTouchMin=15 prefixTokens=400000 cachedTokens=400000 "
        "intervalMin=15 hitPercent=100.0 phase=protect scheduledGapMin=15 actualGapMin=15 "
        "repopulated=0 repopulations=1 forwardSpentUsd=0.000800 capFraction=0.400 stopReason=none\n"
        "event=stop idleSinceLastTouchMin=15 prefixTokens=400000 cachedTokens=0 "
        "intervalMin=15 hitPercent=0.0 phase=protect scheduledGapMin=15 actualGapMin=15 "
        "repopulated=1 repopulations=1 forwardSpentUsd=0.001600 capFraction=0.400 "
        "stopReason=cacheEvictedAgainAfterRepopulation\n"
        "telemetryEvent=return;idleSinceLastTouchMin=300;keepalivePings=3;"
        "keepaliveLastAgeMin=20;divergenceClass=appendOnly;keepalivePhase=ladder;"
        "keepaliveScheduledGapMin=15;keepaliveActualGapMin=15;keepaliveRepopulated=0;"
        "keepaliveRepopulations=1;keepaliveForwardSpentUsd=0.002400;"
        "keepaliveCapFraction=0.400 399000 of 400000 tokens cached\n"
        "telemetryEvent=return;idleSinceLastTouchMin=60;keepalivePings=0;"
        "keepaliveLastAgeMin=-1;divergenceClass=appendOnly;keepalivePhase=dense;"
        "keepaliveScheduledGapMin=-1;keepaliveActualGapMin=-1;keepaliveRepopulated=0;"
        "keepaliveRepopulations=0;keepaliveForwardSpentUsd=0.000000;"
        "keepaliveCapFraction=0.000 400000 of 400000 tokens cached\n"
        "event=ping idleSinceLastTouchMin=15 prefixTokens=400000 cachedTokens=400000 "
        "hitPercent=100.0 phase=bogus scheduledGapMin=15 actualGapMin=14 stopReason=none\n")
    assert len(rows) == 7, rows
    dense, evict, protect, stop, ret, fresh, bogus = rows
    assert (dense["phase"], dense["scheduled_gap"], dense["actual_gap"]) == ("dense", 15, 17)
    assert dense["repopulated"] == 0 and dense["repopulations"] == 0
    assert abs(dense["forward_spent_usd"] - 0.0008) < 1e-12
    assert abs(dense["cap_fraction"] - 0.25) < 1e-12
    assert evict["phase"] == "ladder" and evict["repopulated"] == 1
    assert evict["repopulations"] == 1 and evict["forward_spent_usd"] == 0.0
    assert protect["phase"] == "protect" and stop["phase"] == "protect"
    assert stop["repopulated"] == 1 and stop["repopulations"] == 1
    assert ret["phase"] == "ladder" and ret["gap"] == 20, ret  # diagnostic names
    assert ret["scheduled_gap"] == 15 and ret["repopulations"] == 1
    assert abs(ret["forward_spent_usd"] - 0.0024) < 1e-12
    assert abs(ret["cap_fraction"] - 0.4) < 1e-12
    assert fresh["scheduled_gap"] is None and fresh["actual_gap"] is None, fresh
    assert bogus["phase"] is None, bogus  # unknown phase is not stored
    # Fit keeps the repopulated=1 ladder row, drops only protect.
    assert fit_points(rows) == [(17, 99.8), (47, 0.0), (20, 99.75),
                                (60, 100.0), (15, 100.0)], fit_points(rows)
    assert phase_counts(rows) == {"dense": 2, "ladder": 2, "protect": 2}
    assert repopulation_total(rows) == 1, rows  # stop repeat not counted
    n_late, mean_late, max_late = lateness(rows)
    assert (n_late, max_late) == (4, 2), (n_late, mean_late, max_late)
    assert abs(mean_late - 1.0) < 1e-12  # 2,2,0,0 (early clamps to 0)
    assert lateness([]) == (0, None, None)
    print("self-test OK")


if __name__ == "__main__":
    if "--self-test" in sys.argv:
        self_test()
    else:
        text = "".join(open(p).read() for p in sys.argv[1:]) or sys.stdin.read()
        report(parse_rows(text))
