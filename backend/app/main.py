"""
HTTP API and dashboard.

Run locally:  uvicorn app.main:create_app --factory --reload
"""
from pathlib import Path
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, Query, status
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from sqlalchemy.orm import Session

from . import schemas, services
from .config import Settings, load_settings, validate
from .db import create_schema, make_engine, make_session_factory, session_scope
from .models import Device
from .security import key_matches, split_device_key, token_matches

STATIC = Path(__file__).parent / "static"
MAX_RANGE_MS = 400 * 86_400_000


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or load_settings()
    validate(settings)
    engine = make_engine(settings.database_url)
    create_schema(engine)
    factory = make_session_factory(engine)

    app = FastAPI(title="VWatch", version="0.1.0", docs_url="/docs", redoc_url=None)

    def get_db():
        yield from session_scope(factory)

    Db = Annotated[Session, Depends(get_db)]

    def bearer(authorization: str | None) -> str:
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Missing bearer token",
                                headers={"WWW-Authenticate": "Bearer"})
        return authorization.removeprefix("Bearer ").strip()

    def current_device(db: Db, authorization: Annotated[str | None, Header()] = None) -> Device:
        parts = split_device_key(bearer(authorization))
        device = db.get(Device, parts[0]) if parts else None
        if device is None or not key_matches(parts[1], device.key_hash):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid device key")
        if not device.active:
            raise HTTPException(status.HTTP_403_FORBIDDEN, "Device is disabled")
        return device

    def require_admin(authorization: Annotated[str | None, Header()] = None) -> None:
        if not token_matches(bearer(authorization), settings.admin_token):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid admin token")

    def require_reader(authorization: Annotated[str | None, Header()] = None) -> None:
        token = bearer(authorization)
        if not (token_matches(token, settings.read_token) or token_matches(token, settings.admin_token)):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid token")

    def time_range(from_ms: int, to_ms: int) -> tuple[int, int]:
        if to_ms <= from_ms:
            raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, "to_ms must be after from_ms")
        if to_ms - from_ms > MAX_RANGE_MS:
            raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, "Range is longer than 400 days")
        return from_ms, to_ms

    # ---------------------------------------------------------------- pages

    @app.get("/", include_in_schema=False)
    def dashboard():
        return FileResponse(STATIC / "dashboard.html", headers={"Cache-Control": "no-cache"})

    # Map library used by the dashboard, served from here so the page needs no outside scripts.
    app.mount("/vendor", StaticFiles(directory=STATIC / "vendor"), name="vendor")

    @app.get("/healthz", include_in_schema=False)
    def healthz():
        return {"ok": True}

    # ------------------------------------------------------- bag uploads

    @app.post("/v1/ingest", response_model=schemas.IngestOut, tags=["bags"])
    def ingest(body: schemas.IngestIn, db: Db, device: Annotated[Device, Depends(current_device)]):
        """Upload a batch of finished tracks and health samples. Safe to retry: duplicates are skipped."""
        return services.ingest(db, device, body)

    @app.post("/v1/enroll", response_model=schemas.DeviceKeyOut, tags=["bags"])
    def enroll(body: schemas.EnrollIn, db: Db, authorization: Annotated[str | None, Header()] = None):
        """
        A newly installed app registers itself as a bag, using the enrolment code built
        into the app. The same phone always gets the same bag back, with a fresh key.
        """
        if not settings.enroll_token:
            raise HTTPException(status.HTTP_404_NOT_FOUND, "Self-registration is off")
        if not token_matches(bearer(authorization), settings.enroll_token):
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid enrolment code")
        try:
            return services.enroll(db, body.install_id, body.model, settings.max_auto_devices)
        except services.DeviceDisabled:
            raise HTTPException(status.HTTP_403_FORBIDDEN, "Device is disabled")
        except services.EnrollLimit:
            raise HTTPException(status.HTTP_429_TOO_MANY_REQUESTS, "Too many self-registered bags")

    # ------------------------------------------------- dashboard reads

    reader = [Depends(require_reader)]

    @app.get("/v1/stats/summary", response_model=schemas.SummaryOut, tags=["stats"], dependencies=reader)
    def stats_summary(db: Db, from_ms: int, to_ms: int, device_id: str | None = None):
        f, t = time_range(from_ms, to_ms)
        return services.summary(db, f, t, device_id)

    @app.get("/v1/stats/timeseries", response_model=schemas.TimeseriesOut, tags=["stats"], dependencies=reader)
    def stats_timeseries(
        db: Db,
        from_ms: int,
        to_ms: int,
        bucket: Annotated[str, Query(pattern="^(15m|1h|1d)$")] = "1h",
        tz_offset_min: Annotated[int, Query(ge=-720, le=840)] = 330,
        device_id: str | None = None,
    ):
        """Counts per time bucket, aligned to local time (default IST, +330 minutes)."""
        f, t = time_range(from_ms, to_ms)
        try:
            return services.timeseries(db, f, t, bucket, tz_offset_min, device_id)
        except ValueError as e:
            raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, str(e))

    @app.get("/v1/stats/places", response_model=schemas.PlacesOut, tags=["stats"], dependencies=reader)
    def stats_places(db: Db, from_ms: int, to_ms: int, device_id: str | None = None):
        """People counted and time spent per map square of about 110 m, busiest first."""
        f, t = time_range(from_ms, to_ms)
        return services.places(db, f, t, device_id)

    @app.get("/v1/stats/bags", response_model=list[schemas.BagStatusOut], tags=["stats"], dependencies=reader)
    def stats_bags(db: Db, from_ms: int, to_ms: int):
        f, t = time_range(from_ms, to_ms)
        return services.bag_status(db, f, t, settings.online_window_s)

    # ------------------------------------------------------------ admin

    admin = [Depends(require_admin)]

    def get_device_or_404(db: Session, device_id: str) -> Device:
        device = db.get(Device, device_id)
        if device is None:
            raise HTTPException(status.HTTP_404_NOT_FOUND, "No such device")
        return device

    @app.post("/v1/admin/devices", response_model=schemas.DeviceKeyOut, status_code=201,
              tags=["admin"], dependencies=admin)
    def create_device(body: schemas.DeviceCreate, db: Db):
        """Register a bag. The API key is returned once; store it in the bag's app."""
        try:
            return services.create_device(db, body.device_id, body.name)
        except services.DeviceExists:
            raise HTTPException(status.HTTP_409_CONFLICT, "Device already exists")

    @app.get("/v1/admin/devices", response_model=list[schemas.DeviceOut], tags=["admin"], dependencies=admin)
    def list_devices(db: Db):
        return [services.device_out(d) for d in db.query(Device).order_by(Device.id).all()]

    @app.patch("/v1/admin/devices/{device_id}", response_model=schemas.DeviceOut, tags=["admin"], dependencies=admin)
    def update_device(device_id: str, body: schemas.DeviceUpdate, db: Db):
        device = get_device_or_404(db, device_id)
        if body.name is not None:
            device.name = body.name
        if body.active is not None:
            device.active = body.active
        db.commit()
        return services.device_out(device)

    @app.delete("/v1/admin/devices/{device_id}", response_model=schemas.DeviceDeletedOut,
                tags=["admin"], dependencies=admin)
    def delete_device(device_id: str, db: Db):
        """
        Remove a bag and all its counts, for every date. Cannot be undone. To stop a bag
        but keep its history, set active to false instead.
        """
        return services.delete_device(db, get_device_or_404(db, device_id))

    @app.post("/v1/admin/devices/{device_id}/rotate-key", response_model=schemas.DeviceKeyOut,
              tags=["admin"], dependencies=admin)
    def rotate_key(device_id: str, db: Db):
        """Issue a new key; the old one stops working immediately."""
        return services.rotate_key(db, get_device_or_404(db, device_id))

    return app
