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
ENROLL = "enroll-token-0123456789"
MAX_AUTO = 3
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
    settings = Settings(database_url=url, admin_token=ADMIN, read_token=READ,
                        enroll_token=ENROLL, max_auto_devices=MAX_AUTO)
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


def test_disabled_bag_keeps_its_counts_and_can_be_enabled(client, bag):
    client.post("/v1/ingest", json={"tracks": [track(1, DAY0)]}, headers=auth(bag))
    client.patch("/v1/admin/devices/bag-001", json={"active": False}, headers=auth(ADMIN))
    assert stats(client, "summary", from_ms=DAY0, to_ms=DAY0 + HOUR)["ots"] == 1
    [b] = stats(client, "bags", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert (b["active"], b["online"]) == (False, False)
    client.patch("/v1/admin/devices/bag-001", json={"active": True}, headers=auth(ADMIN))
    assert client.post("/v1/ingest", json={"tracks": []}, headers=auth(bag)).status_code == 200


def test_removed_bag_keeps_all_its_counts(client, bag):
    other = client.post("/v1/admin/devices", json={"device_id": "bag-002", "name": "Bag 2"},
                        headers=auth(ADMIN)).json()["api_key"]
    health = [{"session_id": "s1", "time_ms": DAY0 + i * 10_000, "lat": 12.9716, "lon": 77.5946} for i in range(3)]
    located = dict(track(1, DAY0), lat=12.9716, lon=77.5946)
    client.post("/v1/ingest", json={"tracks": [located, track(2, DAY0, viewer=True, facing=900)], "health": health},
                headers=auth(bag))
    client.post("/v1/ingest", json={"tracks": [track(1, DAY0)]}, headers=auth(other))
    window = {"from_ms": DAY0, "to_ms": DAY0 + HOUR}
    before = [stats(client, "summary", **window), stats(client, "places", **window),
              stats(client, "timeseries", **window, bucket="15m"),
              stats(client, "summary", **window, device_id="bag-001")]
    assert before[0]["ots"] == 3

    r = client.patch("/v1/admin/devices/bag-001", json={"removed": True}, headers=auth(ADMIN))
    assert r.status_code == 200, r.text
    assert (r.json()["removed"], r.json()["active"]) == (True, False)

    after = [stats(client, "summary", **window), stats(client, "places", **window),
             stats(client, "timeseries", **window, bucket="15m"),
             stats(client, "summary", **window, device_id="bag-001")]
    assert after == before  # nothing it counted is gone, and it can still be looked at on its own
    bags = {b["device_id"]: b for b in stats(client, "bags", **window)}
    assert (bags["bag-001"]["removed"], bags["bag-001"]["online"], bags["bag-001"]["ots"]) == (True, False, 2)
    assert bags["bag-002"]["removed"] is False
    assert client.post("/v1/ingest", json={"tracks": []}, headers=auth(bag)).status_code == 403
    assert client.post("/v1/ingest", json={"tracks": []}, headers=auth(other)).status_code == 200


def test_there_is_no_way_to_delete_a_bag(client, bag):
    assert client.delete("/v1/admin/devices/bag-001", headers=auth(ADMIN)).status_code == 405
    assert len(client.get("/v1/admin/devices", headers=auth(ADMIN)).json()) == 1


def test_restored_bag_uploads_again(client, bag):
    client.patch("/v1/admin/devices/bag-001", json={"removed": True}, headers=auth(ADMIN))
    r = client.patch("/v1/admin/devices/bag-001", json={"active": True}, headers=auth(ADMIN))
    assert r.status_code == 409  # enabling alone doesn't bring a removed bag back
    r = client.patch("/v1/admin/devices/bag-001", json={"removed": False}, headers=auth(ADMIN))
    assert (r.json()["removed"], r.json()["active"]) == (False, True)
    assert client.post("/v1/ingest", json={"tracks": []}, headers=auth(bag)).status_code == 200


def test_only_admin_can_remove_a_bag(client, bag):
    assert client.patch("/v1/admin/devices/bag-001", json={"removed": True}).status_code == 401
    assert client.patch("/v1/admin/devices/bag-001", json={"removed": True}, headers=auth(READ)).status_code == 401
    assert client.patch("/v1/admin/devices/bag-001", json={"removed": True}, headers=auth(bag)).status_code == 401


def test_removed_phone_cannot_re_register_and_ids_are_not_reused(client):
    first = enroll(client, PHONE_A).json()
    client.patch(f"/v1/admin/devices/{first['device_id']}", json={"removed": True}, headers=auth(ADMIN))
    assert enroll(client, PHONE_A).status_code == 403
    assert enroll(client, PHONE_B).json()["device_id"] != first["device_id"]


def test_command_line_remove_and_restore(tmp_path, capsys, monkeypatch):
    from app import manage
    monkeypatch.setenv("DATABASE_URL", f"sqlite:///{tmp_path / 'cli.db'}")
    assert manage.main(["create-device", "bag-009", "Spare"]) == 0
    assert manage.main(["remove", "bag-009"]) == 0
    assert "Its counts are kept" in capsys.readouterr().out
    assert manage.main(["enable", "bag-009"]) == 1
    assert manage.main(["list-devices"]) == 0
    assert "removed" in capsys.readouterr().out
    assert manage.main(["restore", "bag-009"]) == 0
    assert manage.main(["disable", "bag-009"]) == 0
    assert manage.main(["remove", "no-such-bag"]) == 1


def test_duplicate_device_id_conflicts(client, bag):
    r = client.post("/v1/admin/devices", json={"device_id": "bag-001", "name": "again"}, headers=auth(ADMIN))
    assert r.status_code == 409


def test_device_id_format_is_enforced(client):
    r = client.post("/v1/admin/devices", json={"device_id": "Bag.1", "name": "x"}, headers=auth(ADMIN))
    assert r.status_code == 422


# ------------------------------------------------------- self-registration

PHONE_A = "a" * 64
PHONE_B = "b" * 64


def enroll(client, install_id, model="OnePlus AC2001", token=ENROLL):
    return client.post("/v1/enroll", json={"install_id": install_id, "model": model}, headers=auth(token))


def test_new_phone_becomes_next_bag_and_can_upload(client):
    client.post("/v1/admin/devices", json={"device_id": "bag-01", "name": "Nord"}, headers=auth(ADMIN))
    r = enroll(client, PHONE_A)
    assert r.status_code == 200, r.text
    out = r.json()
    assert (out["device_id"], out["name"]) == ("bag-02", "OnePlus AC2001 (auto)")
    assert out["api_key"].startswith("bag-02.")
    assert client.post("/v1/ingest", json={"tracks": [track(1, DAY0)]}, headers=auth(out["api_key"])).status_code == 200
    assert enroll(client, PHONE_B).json()["device_id"] == "bag-03"


def test_same_phone_gets_same_bag_with_new_key(client):
    first = enroll(client, PHONE_A).json()
    again = enroll(client, PHONE_A).json()
    assert again["device_id"] == first["device_id"]
    assert again["api_key"] != first["api_key"]
    body = {"tracks": []}
    assert client.post("/v1/ingest", json=body, headers=auth(first["api_key"])).status_code == 401
    assert client.post("/v1/ingest", json=body, headers=auth(again["api_key"])).status_code == 200
    devices = client.get("/v1/admin/devices", headers=auth(ADMIN)).json()
    assert len(devices) == 1


def test_enrolment_needs_the_enrolment_code(client):
    assert client.post("/v1/enroll", json={"install_id": PHONE_A}).status_code == 401
    assert enroll(client, PHONE_A, token=READ).status_code == 401
    assert enroll(client, PHONE_A, token=ADMIN).status_code == 401
    assert enroll(client, "not-a-hash").status_code == 422


def test_disabled_phone_cannot_re_register(client):
    bag_id = enroll(client, PHONE_A).json()["device_id"]
    client.patch(f"/v1/admin/devices/{bag_id}", json={"active": False}, headers=auth(ADMIN))
    assert enroll(client, PHONE_A).status_code == 403


def test_self_registration_is_capped(client):
    for i in range(MAX_AUTO):
        assert enroll(client, f"{i:064x}").status_code == 200
    assert enroll(client, "f" * 64).status_code == 429
    assert enroll(client, f"{0:064x}").status_code == 200  # a known phone still gets its bag back


def test_model_name_is_tidied(client):
    assert enroll(client, PHONE_A, model="  Samsung \n SM-A546E ").json()["name"] == "Samsung SM-A546E (auto)"
    assert enroll(client, PHONE_B, model="").json()["name"] == "Phone (auto)"


def test_self_registration_off_without_code(tmp_path):
    settings = Settings(database_url=f"sqlite:///{tmp_path / 'off.db'}", admin_token=ADMIN, read_token=READ)
    with TestClient(create_app(settings)) as c:
        assert enroll(c, PHONE_A).status_code == 404


def test_enrolment_code_must_be_long_and_distinct(tmp_path):
    url = f"sqlite:///{tmp_path / 'x.db'}"
    with pytest.raises(RuntimeError):
        create_app(Settings(database_url=url, admin_token=ADMIN, read_token=READ, enroll_token="short"))
    with pytest.raises(RuntimeError):
        create_app(Settings(database_url=url, admin_token=ADMIN, read_token=READ, enroll_token=READ))


def test_old_database_gets_install_id_column(tmp_path):
    import sqlite3
    path = tmp_path / "old.db"
    con = sqlite3.connect(path)
    con.execute("CREATE TABLE devices (id VARCHAR(64) PRIMARY KEY, name VARCHAR(128), key_hash VARCHAR(64), "
                "active BOOLEAN, created_ms BIGINT, last_seen_ms BIGINT, last_session_id VARCHAR(64), "
                "last_health_ms BIGINT, last_battery_pct INTEGER, last_charging BOOLEAN, last_temp_c FLOAT, "
                "last_thermal VARCHAR(16), last_fps FLOAT)")
    con.commit()
    con.close()
    settings = Settings(database_url=f"sqlite:///{path}", admin_token=ADMIN, read_token=READ, enroll_token=ENROLL)
    with TestClient(create_app(settings)) as c:
        assert enroll(c, PHONE_A).json()["device_id"] == "bag-01"
        assert enroll(c, PHONE_A).json()["device_id"] == "bag-01"
        # The removed_ms column is added too, so removing works on an old database.
        r = c.patch("/v1/admin/devices/bag-01", json={"removed": True}, headers=auth(ADMIN))
        assert r.json()["removed"] is True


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

    settings = Settings(database_url=url, admin_token=ADMIN, read_token=READ,
                        enroll_token=ENROLL, max_auto_devices=MAX_AUTO)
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


# ------------------------------------------------------------------ location

# Two spots in Bengaluru: Phoenix Marketcity and Forum Mall, several km apart.
MALL_A = (12.9975, 77.6959)
MALL_B = (12.9345, 77.6113)


def at(row, place):
    return row | {"lat": place[0], "lon": place[1]}


def health(time_ms, place=None, session="s1"):
    h = {"session_id": session, "time_ms": time_ms, "battery_pct": 80}
    return at(h, place) if place else h


def test_places_group_people_and_time_by_square(client, bag):
    near_a = (MALL_A[0] + 0.0002, MALL_A[1] - 0.0003)  # ~40 m away: same square
    tracks = [
        at(track(1, DAY0, viewer=True, facing=1500, gender="male"), MALL_A),
        at(track(2, DAY0 + 1000, viewer=True, facing=1500, positive=True, gender="female"), near_a),
        at(track(3, DAY0 + 2000), MALL_A),
        at(track(4, DAY0 + 3000, viewer=True, facing=1500), MALL_B),
        track(5, DAY0 + 4000),  # no location fix
    ]
    samples = [health(DAY0 + i * 10_000, MALL_A) for i in range(12)]       # 2 minutes at mall A
    samples += [health(DAY0 + 200_000 + i * 10_000, MALL_B) for i in range(3)]  # 30 s at mall B
    samples += [health(DAY0 + 300_000 + i * 10_000, (13.0, 77.6)) for i in range(6)]  # walked past, nobody seen
    samples += [health(DAY0 + 400_000)]  # no fix
    r = client.post("/v1/ingest", json={"tracks": tracks, "health": samples}, headers=auth(bag))
    assert r.status_code == 200 and r.json()["accepted_health"] == len(samples)

    p = stats(client, "places", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert (p["located_ots"], p["total_ots"], p["cell_deg"]) == (4, 5, 0.001)
    a, b, walk = p["places"]
    assert (a["lat"], a["lon"]) == (12.998, 77.696)
    assert (a["ots"], a["viewers"], a["positive_reactions"], a["male_viewers"], a["female_viewers"], a["minutes"]) \
        == (3, 2, 1, 1, 1, 2.0)
    assert (b["ots"], b["viewers"], b["minutes"]) == (1, 1, 0.5)
    assert (walk["lat"], walk["lon"], walk["ots"], walk["minutes"]) == (13.0, 77.6, 0, 1.0)


def test_places_follow_bag_and_time_filters(client, bag):
    other = client.post("/v1/admin/devices", json={"device_id": "bag-002", "name": "Bag 2"},
                        headers=auth(ADMIN)).json()["api_key"]
    client.post("/v1/ingest", json={"tracks": [at(track(1, DAY0), MALL_A)]}, headers=auth(bag))
    client.post("/v1/ingest", json={"tracks": [at(track(1, DAY0), MALL_B), at(track(2, DAY0 + 2 * HOUR), MALL_B)]},
                headers=auth(other))
    mine = stats(client, "places", from_ms=DAY0, to_ms=DAY0 + HOUR, device_id="bag-001")
    assert [(x["lat"], x["ots"]) for x in mine["places"]] == [(12.998, 1)]
    hour = stats(client, "places", from_ms=DAY0, to_ms=DAY0 + HOUR)
    assert sorted(x["ots"] for x in hour["places"]) == [1, 1] and hour["total_ots"] == 2
    assert client.get("/v1/stats/places", params={"from_ms": DAY0, "to_ms": DAY0 + HOUR}).status_code == 401


def test_empty_places(client):
    assert stats(client, "places", from_ms=DAY0, to_ms=DAY0 + HOUR) == {
        "from_ms": DAY0, "to_ms": DAY0 + HOUR, "cell_deg": 0.001, "places": [], "located_ots": 0, "total_ots": 0}


@pytest.mark.parametrize("bad", [{"lat": 12.9}, {"lon": 77.6}, {"lat": 91, "lon": 77.6}, {"lat": 12.9, "lon": 181}])
def test_bad_locations_are_rejected(client, bag, bad):
    assert client.post("/v1/ingest", json={"tracks": [track(1, DAY0) | bad]}, headers=auth(bag)).status_code == 422
    assert client.post("/v1/ingest", json={"health": [health(DAY0) | bad]}, headers=auth(bag)).status_code == 422


def test_map_library_is_served(client):
    assert client.get("/vendor/leaflet/leaflet.js").status_code == 200
    assert client.get("/vendor/leaflet/leaflet.css").status_code == 200
    assert client.get("/vendor/leaflet/nothing.js").status_code == 404


def test_old_database_gains_location_columns(tmp_path):
    """Health samples stored before locations existed keep working; new ones carry a place."""
    import sqlalchemy as sa

    url = f"sqlite:///{tmp_path / 'old.db'}"
    engine = make_engine(url)
    with engine.begin() as conn:
        conn.execute(sa.text(
            "CREATE TABLE health_samples (id INTEGER PRIMARY KEY, device_id VARCHAR(64), session_id VARCHAR(64), "
            "time_ms BIGINT, battery_pct INTEGER, charging BOOLEAN, battery_temp_c FLOAT, thermal_status VARCHAR(16), "
            "thermal_headroom FLOAT, fps FLOAT, mean_luma FLOAT, CONSTRAINT uq_health UNIQUE (device_id, time_ms))"))
        conn.execute(sa.text(f"INSERT INTO health_samples (device_id, session_id, time_ms) VALUES ('bag-001','s0',{DAY0})"))
    engine.dispose()
    settings = Settings(database_url=url, admin_token=ADMIN, read_token=READ, enroll_token=ENROLL)
    with TestClient(create_app(settings)) as c:
        key = c.post("/v1/admin/devices", json={"device_id": "bag-001", "name": "Bag 1"},
                     headers=auth(ADMIN)).json()["api_key"]
        assert c.post("/v1/ingest", json={"health": [health(DAY0 + 10_000, MALL_A)]},
                      headers=auth(key)).status_code == 200
        [p] = stats(c, "places", from_ms=DAY0, to_ms=DAY0 + HOUR)["places"]
        assert (p["lat"], p["minutes"]) == (12.998, 0.2)
