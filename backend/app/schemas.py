"""Request and response bodies. Field names match the Android app's CSV columns."""
import time
from typing import Literal

from pydantic import BaseModel, Field, field_validator, model_validator

# Reject timestamps that are clearly wrong (phone clock unset, unit mistakes).
EARLIEST_MS = 1_704_067_200_000  # 2024-01-01T00:00:00Z
FUTURE_SLACK_MS = 24 * 3600 * 1000

DEVICE_ID_PATTERN = r"^[a-z0-9][a-z0-9-]{1,62}$"

# Age bands the app reports, youngest first. Same names as Config.AGE_BANDS in the app.
AGE_BANDS = ("under_20", "20_29", "30_39", "40_49", "50_plus")
AgeBand = Literal["under_20", "20_29", "30_39", "40_49", "50_plus"]


class _Located(BaseModel):
    """Where the bag was: latitude and longitude together, or neither."""
    lat: float | None = Field(default=None, ge=-90, le=90)
    lon: float | None = Field(default=None, ge=-180, le=180)

    @model_validator(mode="after")
    def _pair(self):
        if (self.lat is None) != (self.lon is None):
            raise ValueError("lat and lon must be sent together")
        return self


def _check_time(ms: int) -> int:
    now = int(time.time() * 1000)
    if not EARLIEST_MS <= ms <= now + FUTURE_SLACK_MS:
        raise ValueError("timestamp out of range: expected epoch milliseconds, not in the future")
    return ms


class TrackIn(_Located):
    session_id: str = Field(min_length=1, max_length=64)
    track_id: int = Field(ge=0)
    start_ms: int
    end_ms: int
    facing_ms: int = Field(ge=0)
    is_viewer: bool
    positive_reaction: bool = False
    min_distance_m: float | None = Field(default=None, ge=0, le=100)
    max_distance_m: float | None = Field(default=None, ge=0, le=100)
    mean_abs_yaw: float | None = Field(default=None, ge=0, le=180)
    mean_sharpness: float | None = Field(default=None, ge=0)
    lens: str | None = Field(default=None, max_length=16)
    # The phone's male/female estimate; None when it could not tell.
    gender: Literal["male", "female"] | None = None
    # The phone's age estimate: likeliest band, and P(each band) in AGE_BANDS order. None when it could not tell.
    age_band: AgeBand | None = None
    age_probs: list[float] | None = Field(default=None, min_length=5, max_length=5)

    _times = field_validator("start_ms", "end_ms")(_check_time)

    @field_validator("age_probs")
    @classmethod
    def _probs(cls, v):
        if v is not None:
            if any(not 0 <= p <= 1 for p in v):
                raise ValueError("age_probs must be between 0 and 1")
            if not 0.95 <= sum(v) <= 1.05:
                raise ValueError("age_probs must add up to 1")
        return v

    @model_validator(mode="after")
    def _order(self):
        if self.end_ms < self.start_ms:
            raise ValueError("end_ms is before start_ms")
        if self.facing_ms > self.end_ms - self.start_ms + 1000:
            raise ValueError("facing_ms is longer than the track")
        return self


class HealthIn(_Located):
    session_id: str = Field(min_length=1, max_length=64)
    time_ms: int
    battery_pct: int | None = Field(default=None, ge=0, le=100)
    charging: bool | None = None
    battery_temp_c: float | None = Field(default=None, ge=-40, le=120)
    thermal_status: str | None = Field(default=None, max_length=16)
    thermal_headroom: float | None = Field(default=None, ge=0, le=10)
    fps: float | None = Field(default=None, ge=0, le=240)
    mean_luma: float | None = Field(default=None, ge=0, le=255)

    _time = field_validator("time_ms")(_check_time)


class IngestIn(BaseModel):
    tracks: list[TrackIn] = Field(default_factory=list, max_length=5000)
    health: list[HealthIn] = Field(default_factory=list, max_length=2000)


class IngestOut(BaseModel):
    accepted_tracks: int
    duplicate_tracks: int
    accepted_health: int


class DeviceCreate(BaseModel):
    device_id: str = Field(pattern=DEVICE_ID_PATTERN)
    name: str = Field(min_length=1, max_length=128)


class EnrollIn(BaseModel):
    """A phone registering itself. install_id is a hash, never the raw phone ID."""
    install_id: str = Field(pattern=r"^[0-9a-f]{32,64}$")
    #: Phone maker and model, e.g. "OnePlus AC2001"; becomes the bag's name.
    model: str = Field(default="", max_length=64)


class DeviceUpdate(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=128)
    active: bool | None = None
    #: True hides the bag and stops its uploads; its counts stay. False restores it.
    removed: bool | None = None


class DeviceKeyOut(BaseModel):
    device_id: str
    name: str
    #: Shown once. Put it in the bag's app settings; the server stores only a hash.
    api_key: str


class DeviceOut(BaseModel):
    device_id: str
    name: str
    active: bool
    removed: bool
    created_ms: int
    last_seen_ms: int | None


class SummaryOut(BaseModel):
    from_ms: int
    to_ms: int
    ots: int
    viewers: int
    view_rate: float | None
    positive_reactions: int
    avg_attention_s: float | None
    bags_reporting: int
    # Estimated on the phone; people it could not estimate are in neither count.
    male_ots: int = 0
    female_ots: int = 0
    male_viewers: int = 0
    female_viewers: int = 0
    # Estimated people per age band (every band present, youngest first): sums of each person's
    # band probabilities, so not whole numbers. People without an age estimate are in none.
    ots_by_age: dict[str, float] = Field(default_factory=dict)
    viewers_by_age: dict[str, float] = Field(default_factory=dict)
    age_estimated_ots: int = 0
    age_estimated_viewers: int = 0


class BucketOut(BaseModel):
    start_ms: int
    ots: int
    viewers: int
    positive_reactions: int
    male_viewers: int = 0
    female_viewers: int = 0


class TimeseriesOut(BaseModel):
    from_ms: int
    to_ms: int
    bucket: str
    buckets: list[BucketOut]


class PlaceOut(BaseModel):
    """One map square of about 110 m (0.001 degrees), named by its centre."""
    lat: float
    lon: float
    ots: int
    viewers: int
    positive_reactions: int
    male_viewers: int
    female_viewers: int
    #: Time bags spent in this square during sessions, from their health samples.
    minutes: float


class PlacesOut(BaseModel):
    from_ms: int
    to_ms: int
    #: Size of a square in degrees.
    cell_deg: float
    #: Squares with the most people first; at most a few thousand.
    places: list[PlaceOut]
    #: People counted with a location, and in all (older apps and phones without a fix send none).
    located_ots: int
    total_ots: int


class BagStatusOut(BaseModel):
    device_id: str
    name: str
    active: bool
    #: Removed bags are listed so their counts can still be explained and filtered.
    removed: bool
    online: bool
    last_seen_ms: int | None
    battery_pct: int | None
    charging: bool | None
    temp_c: float | None
    thermal: str | None
    fps: float | None
    ots: int
    viewers: int
