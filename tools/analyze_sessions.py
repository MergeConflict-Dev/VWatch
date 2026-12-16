#!/usr/bin/env python3
"""
Summarise VWatch Phase 0 session logs and check the Phase 0 gate.

Usage:
    python tools/analyze_sessions.py <session_dir_or_parent> [...]

Each session directory holds tracks.csv, health.csv and summary.txt as written
by the app. Pass a parent folder to analyse every session inside it.
Standard library only.
"""
import csv
import statistics
import sys
from collections import Counter
from datetime import datetime
from pathlib import Path

THERMAL_ORDER = ["n/a", "none", "light", "moderate", "severe", "critical", "emergency", "shutdown"]

# Phase 0 gate (proposed): faces found at 3 m or more; phone runs 4 h without serious throttling.
GATE_RANGE_M = 3.0
GATE_HOURS = 4.0
GATE_MIN_FPS = 12.0
GATE_WORST_THERMAL = "moderate"


def read_csv(path: Path):
    if not path.exists():
        return []
    with path.open(newline="", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def pct(values, p):
    if not values:
        return None
    s = sorted(values)
    k = (len(s) - 1) * p / 100
    lo, hi = int(k), min(int(k) + 1, len(s) - 1)
    return s[lo] + (s[hi] - s[lo]) * (k - lo)


def fmt(v, unit="", digits=1):
    return "n/a" if v is None else f"{v:.{digits}f}{unit}"


def find_sessions(paths):
    out = []
    for p in map(Path, paths):
        if (p / "tracks.csv").exists():
            out.append(p)
        elif p.is_dir():
            out.extend(sorted(d for d in p.iterdir() if (d / "tracks.csv").exists()))
    return out


def analyze(session: Path):
    tracks = read_csv(session / "tracks.csv")
    health = read_csv(session / "health.csv")
    print(f"\n=== Session {session.name} ===")

    # ---- Audience
    ots = len(tracks)
    viewers = sum(1 for t in tracks if t["is_viewer"] == "true")
    positive = sum(1 for t in tracks if t["positive_reaction"] == "true")
    rate = 100 * viewers / ots if ots else 0
    print(f"Audience   OTS {ots} | viewers {viewers} ({rate:.0f}%) | positive reactions {positive}")
    if tracks and "gender" in tracks[0]:
        def count(g, viewer_only=False):
            return sum(1 for t in tracks if t["gender"] == g and (not viewer_only or t["is_viewer"] == "true"))
        unknown = ots - count("male") - count("female")
        print(f"Gender     OTS male {count('male')} | female {count('female')} | not estimated {unknown}"
              f" ({100 * unknown / ots:.0f}%)")
        print(f"           viewers male {count('male', True)} | female {count('female', True)}")
    if tracks and "age_band" in tracks[0]:
        bands = ["under_20", "20_29", "30_39", "40_49", "50_plus"]
        ots_age = Counter(t["age_band"] for t in tracks)
        view_age = Counter(t["age_band"] for t in tracks if t["is_viewer"] == "true")
        unknown = ots - sum(ots_age[b] for b in bands)
        print("Age        OTS " + " | ".join(f"{b} {ots_age[b]}" for b in bands) +
              f" | not estimated {unknown} ({100 * unknown / ots:.0f}%)")
        print("           viewers " + " | ".join(f"{b} {view_age[b]}" for b in bands))

    by_hour = Counter()
    by_hour_v = Counter()
    for t in tracks:
        try:
            hour = datetime.strptime(t["start_time"][:19], "%Y-%m-%dT%H:%M:%S").strftime("%H:00")
        except ValueError:
            continue
        by_hour[hour] += 1
        if t["is_viewer"] == "true":
            by_hour_v[hour] += 1
    if by_hour:
        print("By hour    " + " | ".join(f"{h} {by_hour[h]}/{by_hour_v[h]}" for h in sorted(by_hour)) + "  (OTS/viewers)")

    # ---- Range
    far = [v for v in (num(t.get("max_distance_m")) for t in tracks) if v is not None]
    range_ok = None
    if far:
        p50, p90, mx = pct(far, 50), pct(far, 90), max(far)
        share3 = 100 * sum(1 for v in far if v >= GATE_RANGE_M) / len(far)
        print(f"Range      first-seen distance p50 {fmt(p50, ' m')} | p90 {fmt(p90, ' m')} | max {fmt(mx, ' m')}"
              f" | {share3:.0f}% of people first seen at {GATE_RANGE_M:.0f} m or more")
        range_ok = p90 >= GATE_RANGE_M
    else:
        print("Range      no distances: calibrate the lens in the app before the session")

    # ---- Track quality (double counting and blur)
    durations = [num(t["duration_ms"]) / 1000 for t in tracks if num(t["duration_ms"]) is not None]
    sharp = [v for v in (num(t["mean_sharpness"]) for t in tracks) if v is not None]
    if durations:
        short = 100 * sum(1 for d in durations if d < 1.0) / len(durations)
        print(f"Tracks     median length {fmt(statistics.median(durations), ' s')} | under 1 s: {short:.0f}%"
              f"  (many short tracks = people being split and double counted)")
    if sharp:
        print(f"Sharpness  p10 {fmt(pct(sharp, 10), digits=0)} | p50 {fmt(pct(sharp, 50), digits=0)}"
              f" | p90 {fmt(pct(sharp, 90), digits=0)}  (compare sessions: lower = more motion blur)")

    # ---- Device health
    heat_ok = None
    if health:
        times = [num(h["time_ms"]) for h in health]
        hours = (times[-1] - times[0]) / 3_600_000 if len(times) > 1 else 0
        # From app 0.5 the frame rate drops on purpose when nobody is in view or the phone is hot
        # (rate_mode). Judge speed only on samples at full rate, and report time in each mode.
        modes = Counter(h.get("rate_mode") or "full" for h in health)
        full = [h for h in health if (h.get("rate_mode") or "full") == "full"] or health
        fps = [num(h["analysis_fps"]) or 0 for h in full]
        temps = [v for v in (num(h["battery_temp_c"]) for h in health) if v is not None]
        worst = max((h["thermal_status"] for h in health), key=lambda s: THERMAL_ORDER.index(s) if s in THERMAL_ORDER else 0)
        n = max(1, len(fps) // 6)  # first and last sixth of the session
        fps_start, fps_end = statistics.mean(fps[:n]), statistics.mean(fps[-n:])
        unplugged = [h for h in health if h["charging"] == "false"]
        drain = None
        if len(unplugged) > 1:
            dt = (num(unplugged[-1]["time_ms"]) - num(unplugged[0]["time_ms"])) / 3_600_000
            if dt > 0:
                drain = (num(unplugged[0]["battery_pct"]) - num(unplugged[-1]["battery_pct"])) / dt
        print(f"Device     {hours:.1f} h logged | fps start {fps_start:.1f} -> end {fps_end:.1f}"
              f" | max battery {fmt(max(temps) if temps else None, ' C')} | worst thermal {worst}"
              f" | drain {fmt(drain, ' %/h')}")
        if "rate_mode" in health[0]:
            print("Rate modes " + " | ".join(f"{m} {100 * c / len(health):.0f}%" for m, c in modes.most_common())
                  + "  (idle = nobody in view; warm/hot/critical = slowed down for heat)")
        if hours >= GATE_HOURS:
            heat_ok = (THERMAL_ORDER.index(worst) <= THERMAL_ORDER.index(GATE_WORST_THERMAL)
                       and fps_end >= GATE_MIN_FPS
                       and modes["hot"] + modes["critical"] == 0)

    def verdict(ok):
        return "PASS" if ok else ("not enough data" if ok is None else "FAIL")

    print(f"Gate 1     range >= {GATE_RANGE_M:.0f} m (p90): {verdict(range_ok)} | "
          f"{GATE_HOURS:.0f} h without throttling: {verdict(heat_ok)}"
          + ("" if heat_ok is not None else f"  (needs a session of {GATE_HOURS:.0f} h or more)"))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    sessions = find_sessions(sys.argv[1:])
    if not sessions:
        print("No session folders with tracks.csv found.")
        sys.exit(1)
    for s in sessions:
        analyze(s)


if __name__ == "__main__":
    main()
