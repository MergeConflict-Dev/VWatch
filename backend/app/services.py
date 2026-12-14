"""Business logic shared by the API and the command-line tool."""
import time

from sqlalchemy import case, distinct, func, select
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


def ingest(db: Session, device: Device, body: schemas.IngestIn) -> schemas.IngestOut:
    received = now_ms()
    track_rows = [dict(device_id=device.id, received_ms=received, **t.model_dump()) for t in body.tracks]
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


def _where(from_ms: int, to_ms: int, device_id: str | None):
    conds = [TrackEvent.start_ms >= from_ms, TrackEvent.start_ms < to_ms]
    if device_id:
        conds.append(TrackEvent.device_id == device_id)
    return conds


def summary(db: Session, from_ms: int, to_ms: int, device_id: str | None = None) -> schemas.SummaryOut:
    ots, viewers, positive, avg_facing, bags = db.execute(
        select(
            func.count(),
            func.coalesce(func.sum(_viewer), 0),
            func.coalesce(func.sum(_positive), 0),
            func.avg(case((TrackEvent.is_viewer, TrackEvent.facing_ms))),
            func.count(distinct(TrackEvent.device_id)),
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
    )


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
        select(key.label("b"), func.count(), func.coalesce(func.sum(_viewer), 0), func.coalesce(func.sum(_positive), 0))
        .where(*_where(from_ms, to_ms, device_id))
        .group_by("b")
    ).all()
    by_start = {int(b): (int(o), int(v), int(p)) for b, o, v, p in rows}
    return schemas.TimeseriesOut(
        from_ms=from_ms,
        to_ms=to_ms,
        bucket=bucket,
        buckets=[
            schemas.BucketOut(start_ms=s, ots=by_start.get(s, (0, 0, 0))[0],
                              viewers=by_start.get(s, (0, 0, 0))[1],
                              positive_reactions=by_start.get(s, (0, 0, 0))[2])
            for s in starts
        ],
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
