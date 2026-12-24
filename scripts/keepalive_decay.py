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
  stop log row   event=stop ... stopReason=<token>   (context only)
  return row     telemetryEvent=return;idleSinceLastTouchMin=N;
                 keepalivePings=N;keepaliveLastAgeMin=N;
                 divergenceClass=appendOnly;... plus cached/input
                 tokens when the report line carries them
                 (cachedTokens=/prefixTokens= or "X of Y cached").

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
        if event == "stop":
            rows.append({"event": event, "gap": gap, "hit": hit,
                         "stop": f.get("stopReason", "none")})
        elif hit is not None:
            rows.append({"event": event, "gap": gap, "hit": min(max(hit, 0.0), 100.0),
                         "app_changed": f.get("appVersionChanged") == "1"})
    return rows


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
    pts = [(r["gap"], r["hit"]) for r in rows if r["event"] in ("ping", "return")]
    stops = [r for r in rows if r["event"] == "stop"]
    print(f"usable gap rows: {len(pts)}  stop rows: {len(stops)}")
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
        print(f"action: set keepalive interval just under {a['cliff_at']}m; "
              "Option C 25->30m only pays if the cliff is beyond ~30m.")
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
    print("self-test OK")


if __name__ == "__main__":
    if "--self-test" in sys.argv:
        self_test()
    else:
        text = "".join(open(p).read() for p in sys.argv[1:]) or sys.stdin.read()
        report(parse_rows(text))
