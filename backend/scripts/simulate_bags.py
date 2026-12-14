#!/usr/bin/env python3
"""
Simulate ad bags uploading to the backend, for demos and testing the dashboard
before real bags exist. Every number it sends is made up.

    python scripts/simulate_bags.py --url http://localhost:8000 --admin-token $ADMIN_TOKEN \
        --bags 3 --backfill-hours 36 --live

It registers sim-bag-1..N (or issues them new keys if they exist), uploads a
backfill of past hours, then with --live keeps uploading every 30 seconds.
Standard library only.
"""
import argparse
import json
import math
import random
import time
import urllib.error
import urllib.request

# Relative footfall by local hour: quiet mornings, lunch bump, evening peak.
HOURLY_PROFILE = [0.05, 0.02, 0.01, 0.01, 0.02, 0.05, 0.15, 0.35, 0.55, 0.6, 0.65, 0.7,
                  0.85, 0.8, 0.65, 0.6, 0.7, 0.9, 1.0, 1.0, 0.85, 0.6, 0.35, 0.15]
PEAK_PEOPLE_PER_HOUR = 260
IST_OFFSET_S = 19_800


def post(url, path, body, token, method="POST"):
    req = urllib.request.Request(
        url.rstrip("/") + path,
        data=json.dumps(body).encode() if body is not None else None,
        method=method,
        headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read() or b"null")


def register(url, admin_token, device_id, name):
    try:
        return post(url, "/v1/admin/devices", {"device_id": device_id, "name": name}, admin_token)["api_key"]
    except urllib.error.HTTPError as e:
        if e.code != 409:
            raise
        return post(url, f"/v1/admin/devices/{device_id}/rotate-key", None, admin_token)["api_key"]


class Bag:
    def __init__(self, device_id, key, busyness, rng):
        self.device_id, self.key, self.busyness, self.rng = device_id, key, busyness, rng
        self.session = f"sim-{int(time.time())}"
        self.next_track = 1
        self.battery = 100.0
        self.temp = 32.0

    def people(self, t0_ms, t1_ms):
        """Tracks for people passing between t0 and t1."""
        out = []
        t = t0_ms
        while True:
            hour = time.gmtime(t / 1000 + IST_OFFSET_S).tm_hour
            rate_per_ms = PEAK_PEOPLE_PER_HOUR * self.busyness * HOURLY_PROFILE[hour] / 3_600_000
            t += int(self.rng.expovariate(rate_per_ms)) if rate_per_ms > 0 else 3_600_000
            if t >= t1_ms:
                return out
            duration = int(min(20_000, self.rng.lognormvariate(math.log(2500), 0.7)))
            facing = int(duration * self.rng.betavariate(1.4, 2.2))
            viewer = facing >= 1000
            out.append({
                "session_id": self.session, "track_id": self.next_track,
                "start_ms": t, "end_ms": t + duration, "facing_ms": facing,
                "is_viewer": viewer, "positive_reaction": viewer and self.rng.random() < 0.15,
                "min_distance_m": round(self.rng.uniform(0.8, 2.5), 2),
                "max_distance_m": round(self.rng.uniform(2.5, 6.0), 2),
                "mean_abs_yaw": round(self.rng.uniform(5, 35), 1),
                "mean_sharpness": round(self.rng.uniform(40, 400), 1),
                "lens": "wide",
            })
            self.next_track += 1

    def health(self, t_ms):
        self.battery = max(5.0, self.battery - self.rng.uniform(0.02, 0.05))
        self.temp = min(46.0, self.temp + self.rng.uniform(-0.05, 0.08))
        thermal = "none" if self.temp < 39 else "light" if self.temp < 43 else "moderate"
        return {"session_id": self.session, "time_ms": t_ms, "battery_pct": int(self.battery), "charging": False,
                "battery_temp_c": round(self.temp, 1), "thermal_status": thermal,
                "fps": round(self.rng.uniform(13.5, 15.0), 1), "mean_luma": round(self.rng.uniform(60, 160), 1)}

    def upload(self, url, tracks, health):
        for i in range(0, max(len(tracks), 1), 2000):
            post(url, "/v1/ingest", {"tracks": tracks[i:i + 2000], "health": health if i == 0 else []}, self.key)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", default="http://localhost:8000")
    p.add_argument("--admin-token", required=True)
    p.add_argument("--bags", type=int, default=3)
    p.add_argument("--backfill-hours", type=float, default=0)
    p.add_argument("--live", action="store_true", help="keep uploading every --interval seconds")
    p.add_argument("--interval", type=float, default=30)
    p.add_argument("--seed", type=int, default=7)
    a = p.parse_args()

    rng = random.Random(a.seed)
    bags = []
    for i in range(1, a.bags + 1):
        device_id = f"sim-bag-{i}"
        key = register(a.url, a.admin_token, device_id, f"Simulated bag {i}")
        bags.append(Bag(device_id, key, busyness=rng.uniform(0.6, 1.3), rng=random.Random(rng.random())))
    print(f"Registered {len(bags)} simulated bags")

    now = int(time.time() * 1000)
    if a.backfill_hours > 0:
        start = now - int(a.backfill_hours * 3_600_000)
        for bag in bags:
            tracks = bag.people(start, now)
            bag.upload(a.url, tracks, [bag.health(now - 1000)])
            print(f"{bag.device_id}: backfilled {len(tracks)} people over {a.backfill_hours:g} h")

    last = now
    while a.live:
        time.sleep(a.interval)
        t = int(time.time() * 1000)
        for bag in bags:
            tracks = bag.people(last, t)
            bag.upload(a.url, tracks, [bag.health(t)])
        print(f"{time.strftime('%H:%M:%S')} uploaded {sum(1 for _ in bags)} bags")
        last = t


if __name__ == "__main__":
    main()
