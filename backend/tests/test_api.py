import os
import time

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.db import Base, make_engine
from app.main import create_app
from app.services import bucket_starts

ADMIN = "admin-token-0123456789"
READ = "read-token-0123456789"
HOUR = 3_600_000
# A fixed local midnight in IST (UTC+5:30), a few days ago, so data is never "in the future".
IST = 330 * 60_000
DAY0 = ((int(time.time() * 1000) + IST) // 86_400_000 - 3) * 86_400_000 - IST


@pytest.fixture
def client(tmp_path):
    # Set TEST_DATABASE_URL (e.g. a throwaway Postgres) to run the suite against it; default is SQLite.
    url = os.getenv("TEST_DATABASE_URL")
    if url:
        engine = make_engine(url)
        Base.metadata.drop_all(engine)
        engine.dispose()
    else:
        url = f"sqlite:///{tmp_path / 'test.db'}"
    settings = Settings(database_url=url, admin_token=ADMIN, read_token=READ)
    with TestClient(create_app(settings)) as c:
        yield c


def auth(token):
    return {"Authorization": f"Bearer {token}"}


@pytest.fixture
def bag(client):
    r = client.post("/v1/admin/devices", json={"device_id": "bag-001", "name": "Bag 1"}, headers=auth(ADMIN))
    assert r.status_code == 201
    return r.json()["api_key"]


def track(track_id, start, viewer=False, facing=0, positive=False, session="s1", dur=3000, gender=None,
          age=None, age_probs=None):
    return {"gender": gender, "age_band": age, "age_probs": age_probs,
        "session_id": session, "track_id": track_id, "start_ms": start, "end_ms": start + dur,
        "facing_ms": facing, "is_viewer": viewer, "positive_reaction": positive,
        "min_distance_m": 1.2, "max_distance_m": 4.0, "mean_abs_yaw": 12.5, "mean_sharpness": 150.0, "lens": "wide",
    }


def stats(client, path, **params):
    r = client.get(f"/v1/stats/{path}", params=params, headers=auth(READ))
    assert r.status_code == 200, r.text
    return r.json()


# ------------------------------------------------------------------ auth

def test_settings_reject_short_or_shared_tokens(tmp_path):
    url = f"sqlite:///{tmp_path / 'x.db'}"
    with pytest.raises(RuntimeError):
        create_app(Settings(database_url=url, admin_token="short", read_token=READ))
    with pytest.raises(RuntimeError):
        create_app(Settings(database_url=url, admin_token=ADMIN, read_token=ADMIN))


def test_ingest_requires_valid_device_key(client, bag):
    body = {"tracks": [track(1, DAY0)]}
    assert client.post("/v1/ingest", json=body).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth("bag-001.wrong")).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth("nodevice.x")).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth(READ)).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth(bag)).status_code == 200


def test_stats_need_read_or_admin_token(client):
    params = {"from_ms": DAY0, "to_ms": DAY0 + HOUR}
    assert client.get("/v1/stats/summary", params=params).status_code == 401
    assert client.get("/v1/stats/summary", params=params, headers=auth("nope")).status_code == 401
    assert client.get("/v1/stats/summary", params=params, headers=auth(READ)).status_code == 200
    assert client.get("/v1/stats/summary", params=params, headers=auth(ADMIN)).status_code == 200


def test_read_token_cannot_manage_devices(client):
    r = client.post("/v1/admin/devices", json={"device_id": "bag-9", "name": "x"}, headers=auth(READ))
    assert r.status_code == 401


def test_rotate_key_revokes_old_key(client, bag):
    r = client.post("/v1/admin/devices/bag-001/rotate-key", headers=auth(ADMIN))
    new_key = r.json()["api_key"]
    body = {"tracks": [track(1, DAY0)]}
    assert client.post("/v1/ingest", json=body, headers=auth(bag)).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth(new_key)).status_code == 200


def test_disabled_device_is_refused(client, bag):
    client.patch("/v1/admin/devices/bag-001", json={"active": False}, headers=auth(ADMIN))
    assert client.post("/v1/ingest", json={"tracks": []}, headers=auth(bag)).status_code == 403


def test_duplicate_device_id_conflicts(client, bag):
    r = client.post("/v1/admin/devices", json={"device_id": "bag-001", "name": "again"}, headers=auth(ADMIN))
    assert r.status_code == 409


def test_device_id_format_is_enforced(client):
    r = client.post("/v1/admin/devices", json={"device_id": "Bag.1", "name": "x"}, headers=auth(ADMIN))
    assert r.status_code == 422


# ---------------------------------------------------------------- ingest

def test_retried_batch_is_not_double_counted(client, bag):
    body = {"tracks": [track(1, DAY0, viewer=True, facing=1500), track(2, DAY0 + 1000)]}
    first = client.post("/v1/ingest", json=body, headers=auth(bag)).json()
    again = client.post("/v1/ingest", json=body, headers=auth(bag)).json()
    assert first == {"accepted_tracks": 2, "duplicate_tracks": 0, "accepted_health": 0}
    assert again == {"accepted_tracks": 0, "duplicate_tracks": 2, "accepted_health": 0}
    assert stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)["ots"] == 2


def test_same_track_id_in_new_session_is_a_new_person(client, bag):
    body = {"tracks": [track(1, DAY0, session="s1"), track(1, DAY0 + 5000, session="s2")]}
    assert client.post("/v1/ingest", json=body, headers=auth(bag)).json()["accepted_tracks"] == 2


@pytest.mark.parametrize("bad", [
    {"start_ms": 1_000_000},                    # seconds or an unset phone clock
    {"start_ms": DAY0, "end_ms": DAY0 - 1},     # ends before it starts
    {"facing_ms": 60_000},                      # facing longer than the track
    {"track_id": -1},
    {"gender": "other"},                        # only male, female or null
    {"age_band": "25"},                         # only the five bands or null
    {"age_probs": [0.5, 0.5, 0.5, 0, 0]},       # must add up to 1
    {"age_probs": [1, 0, 0, 0]},                # one per band
])
def test_invalid_tracks_are_rejected(client, bag, bad):
    t = track(1, DAY0) | bad
    assert client.post("/v1/ingest", json={"tracks": [t]}, headers=auth(bag)).status_code == 422


def test_large_batch_is_inserted_in_chunks(client, bag):
    body = {"tracks": [track(i, DAY0 + i * 100) for i in range(1200)]}
    assert client.post("/v1/ingest", json=body, headers=auth(bag)).json()["accepted_tracks"] == 1200


def test_health_updates_bag_status(client, bag):
    now = int(time.time() * 1000)
    health = [
        {"session_id": "s1", "time_ms": now - 20_000, "battery_pct": 80, "charging": False,
         "battery_temp_c": 36.0, "thermal_status": "none", "fps": 15.0},
        {"session_id": "s1", "time_ms": now - 10_000, "battery_pct": 79, "charging": False,
         "battery_temp_c": 37.5, "thermal_status": "light", "fps": 14.8},
    ]
    out = client.post("/v1/ingest", json={"health": health, "tracks": [track(1, now - 30_000)]}, headers=auth(bag))
    assert out.json()["accepted_health"] == 2
    [b] = stats(client, "bags", from_ms=now - HOUR, to_ms=now + 1)
    assert b["online"] is True
    assert (b["battery_pct"], b["temp_c"], b["thermal"], b["ots"]) == (79, 37.5, "light", 1)


def test_older_health_does_not_overwrite_newer(client, bag):
    now = int(time.time() * 1000)
    newer = {"session_id": "s1", "time_ms": now - 1000, "battery_pct": 50}
    older = {"session_id": "s1", "time_ms": now - 60_000, "battery_pct": 90}
    client.post("/v1/ingest", json={"health": [newer]}, headers=auth(bag))
    client.post("/v1/ingest", json={"health": [older]}, headers=auth(bag))
    [b] = stats(client, "bags", from_ms=now - HOUR, to_ms=now + 1)
    assert b["battery_pct"] == 50


def test_bag_never_seen_is_offline(client, bag):
    [b] = stats(client, "bags", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert b["online"] is False and b["last_seen_ms"] is None


# ----------------------------------------------------------------- stats

def test_summary_numbers(client, bag):
    body = {"tracks": [
        track(1, DAY0, viewer=True, facing=2000, positive=True),
        track(2, DAY0 + 10, viewer=True, facing=1000),
        track(3, DAY0 + 20),
        track(4, DAY0 + 30),
        track(5, DAY0 + HOUR + 5, viewer=True, facing=4000),  # outside the range
    ]}
    client.post("/v1/ingest", json=body, headers=auth(bag))
    s = stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert s["ots"] == 4
    assert s["viewers"] == 2
    assert s["view_rate"] == 0.5
    assert s["positive_reactions"] == 1
    assert s["avg_attention_s"] == 1.5
    assert s["bags_reporting"] == 1


def test_empty_summary(client):
    s = stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert (s["ots"], s["viewers"], s["view_rate"], s["avg_attention_s"]) == (0, 0, None, None)


def test_summary_filters_by_bag(client, bag):
    other = client.post("/v1/admin/devices", json={"device_id": "bag-002", "name": "Bag 2"},
                        headers=auth(ADMIN)).json()["api_key"]
    client.post("/v1/ingest", json={"tracks": [track(1, DAY0)]}, headers=auth(bag))
    client.post("/v1/ingest", json={"tracks": [track(1, DAY0), track(2, DAY0)]}, headers=auth(other))
    assert stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)["ots"] == 3
    assert stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR, device_id="bag-002")["ots"] == 2


def test_hourly_buckets_follow_local_time_and_fill_gaps(client, bag):
    body = {"tracks": [
        track(1, DAY0 + 10 * 60_000),                                   # 00:10 IST
        track(2, DAY0 + 50 * 60_000, viewer=True, facing=1200),         # 00:50 IST
        track(3, DAY0 + 2 * HOUR + 5 * 60_000, viewer=True, facing=1500, positive=True),  # 02:05 IST
    ]}
    client.post("/v1/ingest", json=body, headers=auth(bag))
    ts = stats(client, "timeseries", from_ms=DAY0, to_ms=DAY0 + 3 * HOUR, bucket="1h", tz_offset_min=330)
    assert [b["start_ms"] for b in ts["buckets"]] == [DAY0, DAY0 + HOUR, DAY0 + 2 * HOUR]
    assert [(b["ots"], b["viewers"], b["positive_reactions"]) for b in ts["buckets"]] == [(2, 1, 0), (0, 0, 0), (1, 1, 1)]


def test_daily_buckets_split_at_local_midnight(client, bag):
    # 23:30 IST on day 0 and 00:30 IST on day 1 fall on different local days.
    body = {"tracks": [track(1, DAY0 + 23 * HOUR + 30 * 60_000), track(2, DAY0 + 24 * HOUR + 30 * 60_000)]}
    client.post("/v1/ingest", json=body, headers=auth(bag))
    ts = stats(client, "timeseries", from_ms=DAY0, to_ms=DAY0 + 2 * 86_400_000, bucket="1d", tz_offset_min=330)
    assert [b["ots"] for b in ts["buckets"]] == [1, 1]


def test_too_many_buckets_is_rejected(client):
    r = client.get("/v1/stats/timeseries", headers=auth(READ),
                   params={"from_ms": DAY0 - 300 * 86_400_000, "to_ms": DAY0, "bucket": "15m"})
    assert r.status_code == 422


def test_bad_range_is_rejected(client):
    r = client.get("/v1/stats/summary", headers=auth(READ), params={"from_ms": DAY0, "to_ms": DAY0})
    assert r.status_code == 422


def test_bucket_starts_align_partial_first_bucket():
    # A range starting at 00:20 local still uses buckets that start on the local hour.
    starts = bucket_starts(DAY0 + 20 * 60_000, DAY0 + 2 * HOUR, HOUR, IST)
    assert starts == [DAY0, DAY0 + HOUR]


def test_dashboard_page_is_served(client):
    r = client.get("/")
    assert r.status_code == 200 and "VWatch" in r.text


# ------------------------------------------------------------------ male / female

def test_gender_counts(client, bag):
    tracks = [
        track(1, DAY0, viewer=True, facing=2000, gender="male"),
        track(2, DAY0 + 1000, gender="male"),
        track(3, DAY0 + 2000, viewer=True, facing=1500, gender="female"),
        track(4, DAY0 + 3000, viewer=True, facing=1500),            # not estimated
        {k: v for k, v in track(5, DAY0 + 4000).items() if k != "gender"},  # older app: no field at all
    ]
    assert client.post("/v1/ingest", json={"tracks": tracks}, headers=auth(bag)).status_code == 200
    s = stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert (s["ots"], s["viewers"]) == (5, 3)
    assert (s["male_ots"], s["female_ots"], s["male_viewers"], s["female_viewers"]) == (2, 1, 1, 1)
    ts = stats(client, "timeseries", from_ms=DAY0, to_ms=DAY0 + HOUR, bucket="1h", tz_offset_min=330)
    b = ts["buckets"][0]
    assert (b["male_viewers"], b["female_viewers"]) == (1, 1)


def test_old_database_gains_gender_column(tmp_path):
    """A database made before the gender column existed is upgraded on start, keeping its rows."""
    import sqlalchemy as sa

    url = f"sqlite:///{tmp_path / 'old.db'}"
    engine = make_engine(url)
    with engine.begin() as conn:
        conn.execute(sa.text(
            "CREATE TABLE track_events (id INTEGER PRIMARY KEY, device_id VARCHAR(64), session_id VARCHAR(64), "
            "track_id BIGINT, start_ms BIGINT, end_ms BIGINT, facing_ms INTEGER, is_viewer BOOLEAN, "
            "positive_reaction BOOLEAN, min_distance_m FLOAT, max_distance_m FLOAT, mean_abs_yaw FLOAT, "
            "mean_sharpness FLOAT, lens VARCHAR(16), received_ms BIGINT, "
            "CONSTRAINT uq_track UNIQUE (device_id, session_id, track_id))"))
        conn.execute(sa.text(
            f"INSERT INTO track_events (device_id, session_id, track_id, start_ms, end_ms, facing_ms, is_viewer, "
            f"positive_reaction, received_ms) VALUES ('bag-001', 's0', 1, {DAY0}, {DAY0 + 1000}, 0, 0, 0, {DAY0})"))
    engine.dispose()

    settings = Settings(database_url=url, admin_token=ADMIN, read_token=READ)
    with TestClient(create_app(settings)) as c:
        create_app(settings)  # a second start finds the column already there
        s = stats(c, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
        assert (s["ots"], s["male_ots"], s["female_ots"]) == (1, 0, 0)
        assert sum(s["ots_by_age"].values()) == 0


# ------------------------------------------------------------------ age bands

def test_age_mix_adds_up_probabilities(client, bag):
    tracks = [
        track(1, DAY0, viewer=True, facing=2000, age="20_29", age_probs=[0.1, 0.6, 0.3, 0, 0]),
        track(2, DAY0 + 1000, age="30_39", age_probs=[0, 0.4, 0.6, 0, 0]),
        track(3, DAY0 + 2000, viewer=True, facing=1500, age="50_plus", age_probs=[0, 0, 0, 0.2, 0.8]),
        track(4, DAY0 + 3000, viewer=True, facing=1500),  # not estimated
    ]
    assert client.post("/v1/ingest", json={"tracks": tracks}, headers=auth(bag)).status_code == 200
    s = stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert list(s["ots_by_age"]) == ["under_20", "20_29", "30_39", "40_49", "50_plus"]
    assert s["ots_by_age"] == {"under_20": 0.1, "20_29": 1.0, "30_39": 0.9, "40_49": 0.2, "50_plus": 0.8}
    assert s["viewers_by_age"] == {"under_20": 0.1, "20_29": 0.6, "30_39": 0.3, "40_49": 0.2, "50_plus": 0.8}
    assert (s["age_estimated_ots"], s["age_estimated_viewers"]) == (3, 2)


def test_empty_period_has_every_age_band(client):
    s = stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert s["viewers_by_age"] == {b: 0 for b in ["under_20", "20_29", "30_39", "40_49", "50_plus"]}
