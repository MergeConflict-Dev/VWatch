"""
Database tables. Everything stored is anonymous: counts, durations, angles,
distances, device health and the bag's rough location. No images, face data or personal identifiers.
"""
from sqlalchemy import BigInteger, Boolean, Float, ForeignKey, Index, Integer, String, UniqueConstraint
from sqlalchemy.orm import Mapped, mapped_column

from .db import Base


class Device(Base):
    """One ad bag (phone or module) allowed to upload."""

    __tablename__ = "devices"
    # Same name as the index create_schema() adds to older databases.
    __table_args__ = (Index("ix_devices_install_id", "install_id", unique=True),)

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    name: Mapped[str] = mapped_column(String(128))
    key_hash: Mapped[str] = mapped_column(String(64))
    active: Mapped[bool] = mapped_column(Boolean, default=True)
    created_ms: Mapped[int] = mapped_column(BigInteger)
    #: Set when the phone registered itself: a hash of the phone's app-specific ID, so a
    #: reinstall on the same phone gets the same bag back. Null for bags made by an admin.
    install_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    #: When the bag was removed, or None. A removed bag is hidden from the bag list and can't
    #: upload, but everything it counted stays in the totals. Bags are never deleted.
    removed_ms: Mapped[int | None] = mapped_column(BigInteger, nullable=True)

    # Latest state, updated on every upload, for the bag status table.
    last_seen_ms: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    last_session_id: Mapped[str | None] = mapped_column(String(64), nullable=True)
    last_health_ms: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    last_battery_pct: Mapped[int | None] = mapped_column(Integer, nullable=True)
    last_charging: Mapped[bool | None] = mapped_column(Boolean, nullable=True)
    last_temp_c: Mapped[float | None] = mapped_column(Float, nullable=True)
    last_thermal: Mapped[str | None] = mapped_column(String(16), nullable=True)
    last_fps: Mapped[float | None] = mapped_column(Float, nullable=True)


class TrackEvent(Base):
    """One person-track from a bag: an opportunity to see, possibly a viewer."""

    __tablename__ = "track_events"
    __table_args__ = (
        # Re-sent batches are ignored, so retries never double count.
        UniqueConstraint("device_id", "session_id", "track_id", name="uq_track"),
        Index("ix_track_start", "start_ms"),
        Index("ix_track_device_start", "device_id", "start_ms"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    device_id: Mapped[str] = mapped_column(ForeignKey("devices.id"))
    session_id: Mapped[str] = mapped_column(String(64))
    track_id: Mapped[int] = mapped_column(BigInteger)
    start_ms: Mapped[int] = mapped_column(BigInteger)
    end_ms: Mapped[int] = mapped_column(BigInteger)
    facing_ms: Mapped[int] = mapped_column(Integer)
    is_viewer: Mapped[bool] = mapped_column(Boolean)
    positive_reaction: Mapped[bool] = mapped_column(Boolean, default=False)
    min_distance_m: Mapped[float | None] = mapped_column(Float, nullable=True)
    max_distance_m: Mapped[float | None] = mapped_column(Float, nullable=True)
    mean_abs_yaw: Mapped[float | None] = mapped_column(Float, nullable=True)
    mean_sharpness: Mapped[float | None] = mapped_column(Float, nullable=True)
    lens: Mapped[str | None] = mapped_column(String(16), nullable=True)
    # "male", "female", or None when the phone could not estimate it (face too small,
    # side-on or blurred). An estimate from a model, never stored with any face data.
    gender: Mapped[str | None] = mapped_column(String(8), nullable=True)
    # Likeliest of schemas.AGE_BANDS, or None when the phone could not estimate age.
    age_band: Mapped[str | None] = mapped_column(String(8), nullable=True)
    # P(each band), averaged on the phone. The age mix adds these up rather than counting
    # age_band, which would lose most people in their 30s and 40s (see tools/face/README.md).
    age_p_under_20: Mapped[float | None] = mapped_column(Float, nullable=True)
    age_p_20_29: Mapped[float | None] = mapped_column(Float, nullable=True)
    age_p_30_39: Mapped[float | None] = mapped_column(Float, nullable=True)
    age_p_40_49: Mapped[float | None] = mapped_column(Float, nullable=True)
    age_p_50_plus: Mapped[float | None] = mapped_column(Float, nullable=True)
    # Where the bag was when this person passed: the phone's latest location fix (about
    # 50-100 m accurate, rounded to 4 decimals). None when the phone had no recent fix.
    lat: Mapped[float | None] = mapped_column(Float, nullable=True)
    lon: Mapped[float | None] = mapped_column(Float, nullable=True)
    received_ms: Mapped[int] = mapped_column(BigInteger)


class HealthSample(Base):
    """Battery, heat and frame rate from a bag, every few seconds."""

    __tablename__ = "health_samples"
    __table_args__ = (
        UniqueConstraint("device_id", "time_ms", name="uq_health"),
        Index("ix_health_device_time", "device_id", "time_ms"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    device_id: Mapped[str] = mapped_column(ForeignKey("devices.id"))
    session_id: Mapped[str] = mapped_column(String(64))
    time_ms: Mapped[int] = mapped_column(BigInteger)
    battery_pct: Mapped[int | None] = mapped_column(Integer, nullable=True)
    charging: Mapped[bool | None] = mapped_column(Boolean, nullable=True)
    battery_temp_c: Mapped[float | None] = mapped_column(Float, nullable=True)
    thermal_status: Mapped[str | None] = mapped_column(String(16), nullable=True)
    thermal_headroom: Mapped[float | None] = mapped_column(Float, nullable=True)
    fps: Mapped[float | None] = mapped_column(Float, nullable=True)
    mean_luma: Mapped[float | None] = mapped_column(Float, nullable=True)
    # Where the bag was (same as TrackEvent.lat/lon): gives time spent per place.
    lat: Mapped[float | None] = mapped_column(Float, nullable=True)
    lon: Mapped[float | None] = mapped_column(Float, nullable=True)
