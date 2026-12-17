"""Business logic shared by the API and the command-line tool."""
import re
import time

from sqlalchemy import Integer, case, cast, delete, distinct, func, select
from sqlalchemy.exc import IntegrityError
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.orm import Session

from . import schemas
from .models import Device, HealthSample, TrackEvent
from .security import new_device_key

BUCKET_MS = {"15m": 15 * 60_000, "1h": 3_600_000, "1d": 86_400_000}
MAX_BUCKETS = 2000
INSERT_CHUNK = 200


def now_ms() -> int:
    return int(time.time() * 1000)


# ------------------------------------------------------------------ devices

class DeviceExists(Exception):
    pass


def create_device(db: Session, device_id: str, name: str) -> schemas.DeviceKeyOut:
    if db.get(Device, device_id) is not None:
        raise DeviceExists(device_id)
    api_key, key_hash = new_device_key(device_id)
    db.add(Device(id=device_id, name=name, key_hash=key_hash, active=True, created_ms=now_ms()))
    db.commit()
    return schemas.DeviceKeyOut(device_id=device_id, name=name, api_key=api_key)


def rotate_key(db: Session, device: Device) -> schemas.DeviceKeyOut:
    api_key, key_hash = new_device_key(device.id)
    device.key_hash = key_hash
    db.commit()
    return schemas.DeviceKeyOut(device_id=device.id, name=device.name, api_key=api_key)


class DeviceDisabled(Exception):
    pass


class EnrollLimit(Exception):
    pass


AUTO_ID = re.compile(r"^bag-(\d+)$")


def _next_bag_id(db: Session) -> str:
    """bag-01, bag-02, ...: one more than the highest number in use, admin-made bags included."""
    numbers = [int(m.group(1)) for (i,) in db.execute(select(Device.id)) if (m := AUTO_ID.match(i))]
    return f"bag-{max(numbers, default=0) + 1:02d}"


def enroll(db: Session, install_id: str, model: str, max_auto_devices: int) -> schemas.DeviceKeyOut:
    """
    Register a phone as a bag, or, if this phone registered before (a reinstall, or a
    retry after a lost reply), give the same bag a new key. Two phones registering at
    the same moment can pick the same number; the loser retries with the next one.
    """
    name = " ".join(model.split())[:56] or "Phone"
    for _ in range(5):
        device = db.scalar(select(Device).where(Device.install_id == install_id))
        if device is not None:
            if not device.active:
                raise DeviceDisabled(device.id)
            return rotate_key(db, device)
        if db.scalar(select(func.count()).where(Device.install_id.is_not(None))) >= max_auto_devices:
            raise EnrollLimit()
        device_id = _next_bag_id(db)
        api_key, key_hash = new_device_key(device_id)
        db.add(Device(id=device_id, name=f"{name} (auto)", key_hash=key_hash, active=True,
                      created_ms=now_ms(), install_id=install_id))
        try:
            db.commit()
        except IntegrityError:
            db.rollback()
            continue
        return schemas.DeviceKeyOut(device_id=device_id, name=f"{name} (auto)", api_key=api_key)
    raise RuntimeError("Could not pick a free bag ID")


def delete_device(db: Session, device: Device) -> schemas.DeviceDeletedOut:
    """
    Remove a bag and everything it uploaded. Cannot be undone. Its key stops working, so a
    phone still using it stops uploading; a reinstall would register it again as a new bag.
    To stop a bag but keep its history, disable it instead.
    """
    tracks = db.execute(delete(TrackEvent).where(TrackEvent.device_id == device.id)).rowcount
    health = db.execute(delete(HealthSample).where(HealthSample.device_id == device.id)).rowcount
    out = schemas.DeviceDeletedOut(device_id=device.id, name=device.name,
                                   tracks_deleted=tracks, health_deleted=health)
    db.delete(device)
    db.commit()
    return out


def device_out(d: Device) -> schemas.DeviceOut:
    return schemas.DeviceOut(
        device_id=d.id, name=d.name, active=d.active, created_ms=d.created_ms, last_seen_ms=d.last_seen_ms
    )


# ------------------------------------------------------------------- ingest

def _insert_ignoring_duplicates(db: Session, model, rows: list[dict], keys: list[str]) -> int:
    """Insert rows; rows that collide with the unique key are skipped. Returns rows inserted."""
    if not rows:
        return 0
    dialect = db.get_bind().dialect.name
    insert_fn = pg_insert if dialect == "postgresql" else sqlite_insert
    inserted = 0
    for i in range(0, len(rows), INSERT_CHUNK):
        stmt = (
            insert_fn(model)
            .values(rows[i:i + INSERT_CHUNK])
            .on_conflict_do_nothing(index_elements=keys)
            # rowcount is unreliable for multi-row inserts (psycopg reports -1), so count what came back.
            .returning(model.id)
        )
        inserted += len(db.execute(stmt).all())
    return inserted


def _track_row(device_id: str, received: int, t: schemas.TrackIn) -> dict:
    row = t.model_dump(exclude={"age_probs"})
    probs = t.age_probs or [None] * len(schemas.AGE_BANDS)
    row.update({f"age_p_{b}": p for b, p in zip(schemas.AGE_BANDS, probs)})
    return dict(device_id=device_id, received_ms=received, **row)


def ingest(db: Session, device: Device, body: schemas.IngestIn) -> schemas.IngestOut:
    received = now_ms()
    track_rows = [_track_row(device.id, received, t) for t in body.tracks]
    health_rows = [dict(device_id=device.id, **h.model_dump()) for h in body.health]

    tracks_in = _insert_ignoring_duplicates(db, TrackEvent, track_rows, ["device_id", "session_id", "track_id"])
    health_in = _insert_ignoring_duplicates(db, HealthSample, health_rows, ["device_id", "time_ms"])

    device.last_seen_ms = received
    if body.tracks:
        device.last_session_id = body.tracks[-1].session_id
    latest = max(body.health, key=lambda h: h.time_ms, default=None)
    if latest is not None and (device.last_health_ms is None or latest.time_ms >= device.last_health_ms):
        device.last_health_ms = latest.time_ms
        device.last_session_id = latest.session_id
        device.last_battery_pct = latest.battery_pct
        device.last_charging = latest.charging
        device.last_temp_c = latest.battery_temp_c
        device.last_thermal = latest.thermal_status
        device.last_fps = latest.fps
    db.commit()
    return schemas.IngestOut(
        accepted_tracks=tracks_in,
        duplicate_tracks=len(track_rows) - tracks_in,
        accepted_health=health_in,
    )


# -------------------------------------------------------------------- stats

_viewer = case((TrackEvent.is_viewer, 1), else_=0)
_positive = case((TrackEvent.positive_reaction, 1), else_=0)
_male = case((TrackEvent.gender == "male", 1), else_=0)
_female = case((TrackEvent.gender == "female", 1), else_=0)
_male_viewer = case(((TrackEvent.gender == "male") & TrackEvent.is_viewer, 1), else_=0)
_female_viewer = case(((TrackEvent.gender == "female") & TrackEvent.is_viewer, 1), else_=0)


def _sum(expr):
    return func.coalesce(func.sum(expr), 0)


def _where(from_ms: int, to_ms: int, device_id: str | None):
    conds = [TrackEvent.start_ms >= from_ms, TrackEvent.start_ms < to_ms]
    if device_id:
        conds.append(TrackEvent.device_id == device_id)
    return conds


def summary(db: Session, from_ms: int, to_ms: int, device_id: str | None = None) -> schemas.SummaryOut:
    ots, viewers, positive, avg_facing, bags, m_ots, f_ots, m_view, f_view = db.execute(
        select(
            func.count(),
            _sum(_viewer),
            _sum(_positive),
            func.avg(case((TrackEvent.is_viewer, TrackEvent.facing_ms))),
            func.count(distinct(TrackEvent.device_id)),
            _sum(_male),
            _sum(_female),
            _sum(_male_viewer),
            _sum(_female_viewer),
        ).where(*_where(from_ms, to_ms, device_id))
    ).one()
    ots, viewers = int(ots), int(viewers)
    return schemas.SummaryOut(
        from_ms=from_ms,
        to_ms=to_ms,
        ots=ots,
        viewers=viewers,
        view_rate=round(viewers / ots, 4) if ots else None,
        positive_reactions=int(positive),
        avg_attention_s=round(float(avg_facing) / 1000, 2) if avg_facing is not None else None,
        bags_reporting=int(bags),
        male_ots=int(m_ots),
        female_ots=int(f_ots),
        male_viewers=int(m_view),
        female_viewers=int(f_view),
        **_by_age(db, from_ms, to_ms, device_id),
    )


def _by_age(db: Session, from_ms: int, to_ms: int, device_id: str | None) -> dict:
    cols = [getattr(TrackEvent, f"age_p_{b}") for b in schemas.AGE_BANDS]
    has_age = TrackEvent.age_p_under_20.is_not(None)
    viewer_with_age = TrackEvent.is_viewer & has_age
    row = db.execute(
        select(
            _sum(case((has_age, 1), else_=0)),
            _sum(case((viewer_with_age, 1), else_=0)),
            *[_sum(c) for c in cols],
            *[_sum(case((viewer_with_age, c), else_=0.0)) for c in cols],
        ).where(*_where(from_ms, to_ms, device_id))
    ).one()
    n = len(cols)
    return {
        "age_estimated_ots": int(row[0]),
        "age_estimated_viewers": int(row[1]),
        "ots_by_age": {b: round(float(v), 2) for b, v in zip(schemas.AGE_BANDS, row[2:2 + n])},
        "viewers_by_age": {b: round(float(v), 2) for b, v in zip(schemas.AGE_BANDS, row[2 + n:])},
    }


def bucket_starts(from_ms: int, to_ms: int, size: int, offset_ms: int) -> list[int]:
    """Bucket boundaries aligned to the viewer's local clock (offset_ms east of UTC)."""
    first = ((from_ms + offset_ms) // size) * size - offset_ms
    return list(range(first, to_ms, size))


def timeseries(
    db: Session, from_ms: int, to_ms: int, bucket: str, tz_offset_min: int, device_id: str | None = None
) -> schemas.TimeseriesOut:
    size = BUCKET_MS[bucket]
    offset = tz_offset_min * 60_000
    starts = bucket_starts(from_ms, to_ms, size, offset)
    if len(starts) > MAX_BUCKETS:
        raise ValueError(f"too many buckets ({len(starts)}); use a larger bucket or a shorter range")

    key = ((TrackEvent.start_ms + offset) // size) * size - offset
    rows = db.execute(
        select(key.label("b"), func.count(), _sum(_viewer), _sum(_positive), _sum(_male_viewer), _sum(_female_viewer))
        .where(*_where(from_ms, to_ms, device_id))
        .group_by("b")
    ).all()
    by_start = {int(r[0]): tuple(int(v) for v in r[1:]) for r in rows}
    empty = (0, 0, 0, 0, 0)
    return schemas.TimeseriesOut(
        from_ms=from_ms,
        to_ms=to_ms,
        bucket=bucket,
        buckets=[
            schemas.BucketOut(start_ms=s, **dict(zip(
                ("ots", "viewers", "positive_reactions", "male_viewers", "female_viewers"), by_start.get(s, empty))))
            for s in starts
        ],
    )


# Map squares are 0.001 degrees: about 110 m north-south, and 100-110 m east-west in India.
PLACE_CELL_DEG = 0.001
MAX_PLACES = 3000
#: How often the app writes a health sample during a session (Config.HEALTH_LOG_INTERVAL_MS).
HEALTH_SAMPLE_S = 10


def _cell(col):
    """The map square a latitude or longitude falls in, as a whole number (portable to SQLite and Postgres)."""
    return cast(func.round(col / PLACE_CELL_DEG), Integer)


def places(db: Session, from_ms: int, to_ms: int, device_id: str | None = None) -> schemas.PlacesOut:
    """People counted and time spent per map square, busiest first."""
    ky, kx = _cell(TrackEvent.lat).label("ky"), _cell(TrackEvent.lon).label("kx")
    people = db.execute(
        select(ky, kx, func.count(), _sum(_viewer), _sum(_positive), _sum(_male_viewer), _sum(_female_viewer))
        .where(*_where(from_ms, to_ms, device_id), TrackEvent.lat.is_not(None), TrackEvent.lon.is_not(None))
        .group_by("ky", "kx")
    ).all()

    hy, hx = _cell(HealthSample.lat).label("ky"), _cell(HealthSample.lon).label("kx")
    conds = [HealthSample.time_ms >= from_ms, HealthSample.time_ms < to_ms,
             HealthSample.lat.is_not(None), HealthSample.lon.is_not(None)]
    if device_id:
        conds.append(HealthSample.device_id == device_id)
    presence = db.execute(select(hy, hx, func.count()).where(*conds).group_by("ky", "kx")).all()

    cells: dict[tuple[int, int], list[float]] = {}
    for y, x, *counts in people:
        cells[(int(y), int(x))] = [int(c) for c in counts] + [0.0]
    for y, x, samples in presence:
        cells.setdefault((int(y), int(x)), [0, 0, 0, 0, 0, 0.0])[5] = round(int(samples) * HEALTH_SAMPLE_S / 60, 1)

    total = db.scalar(select(func.count()).where(*_where(from_ms, to_ms, device_id))) or 0
    located = sum(int(r[2]) for r in people)
    ranked = sorted(cells.items(), key=lambda kv: (-kv[1][0], -kv[1][5], kv[0]))[:MAX_PLACES]
    return schemas.PlacesOut(
        from_ms=from_ms,
        to_ms=to_ms,
        cell_deg=PLACE_CELL_DEG,
        places=[
            schemas.PlaceOut(
                lat=round(y * PLACE_CELL_DEG, 4), lon=round(x * PLACE_CELL_DEG, 4),
                ots=v[0], viewers=v[1], positive_reactions=v[2], male_viewers=v[3], female_viewers=v[4], minutes=v[5],
            )
            for (y, x), v in ranked
        ],
        located_ots=located,
        total_ots=int(total),
    )


def bag_status(db: Session, from_ms: int, to_ms: int, online_window_s: int) -> list[schemas.BagStatusOut]:
    counts = {
        d: (int(o), int(v))
        for d, o, v in db.execute(
            select(TrackEvent.device_id, func.count(), func.coalesce(func.sum(_viewer), 0))
            .where(*_where(from_ms, to_ms, None))
            .group_by(TrackEvent.device_id)
        ).all()
    }
    now = now_ms()
    out = []
    for d in db.scalars(select(Device).order_by(Device.id)).all():
        ots, viewers = counts.get(d.id, (0, 0))
        out.append(
            schemas.BagStatusOut(
                device_id=d.id,
                name=d.name,
                active=d.active,
                online=d.active and d.last_seen_ms is not None and now - d.last_seen_ms <= online_window_s * 1000,
                last_seen_ms=d.last_seen_ms,
                battery_pct=d.last_battery_pct,
                charging=d.last_charging,
                temp_c=d.last_temp_c,
                thermal=d.last_thermal,
                fps=d.last_fps,
                ots=ots,
                viewers=viewers,
            )
        )
    return out
