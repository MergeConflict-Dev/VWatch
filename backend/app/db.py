from collections.abc import Iterator

from sqlalchemy import create_engine, inspect, text
from sqlalchemy.engine import Engine
from sqlalchemy.orm import DeclarativeBase, Session, sessionmaker


class Base(DeclarativeBase):
    pass


def make_engine(url: str) -> Engine:
    connect_args = {"check_same_thread": False} if url.startswith("sqlite") else {}
    return create_engine(url, pool_pre_ping=True, connect_args=connect_args)


# Columns added after the first release. create_all() makes new tables but never
# alters existing ones, so these are added here. Each entry: table, column, SQL type.
ADDED_COLUMNS = [
    ("track_events", "gender", "VARCHAR(8)"),
    ("track_events", "age_band", "VARCHAR(8)"),
    ("track_events", "age_p_under_20", "FLOAT"),
    ("track_events", "age_p_20_29", "FLOAT"),
    ("track_events", "age_p_30_39", "FLOAT"),
    ("track_events", "age_p_40_49", "FLOAT"),
    ("track_events", "age_p_50_plus", "FLOAT"),
    ("devices", "install_id", "VARCHAR(64)"),
    ("track_events", "lat", "FLOAT"),
    ("track_events", "lon", "FLOAT"),
    ("health_samples", "lat", "FLOAT"),
    ("health_samples", "lon", "FLOAT"),
    ("devices", "removed_ms", "BIGINT"),
]
# Indexes on added columns. IF NOT EXISTS works on SQLite and Postgres.
ADDED_INDEXES = [
    "CREATE UNIQUE INDEX IF NOT EXISTS ix_devices_install_id ON devices (install_id)",
]


def create_schema(engine: Engine) -> None:
    """Create missing tables, then add columns that older databases lack. Safe to run every start."""
    Base.metadata.create_all(engine)
    insp = inspect(engine)
    with engine.begin() as conn:
        for table, column, sql_type in ADDED_COLUMNS:
            if column not in {c["name"] for c in insp.get_columns(table)}:
                conn.execute(text(f"ALTER TABLE {table} ADD COLUMN {column} {sql_type}"))
        for sql in ADDED_INDEXES:
            conn.execute(text(sql))


def make_session_factory(engine: Engine) -> sessionmaker[Session]:
    return sessionmaker(bind=engine, autoflush=False, expire_on_commit=False)


def session_scope(factory: sessionmaker[Session]) -> Iterator[Session]:
    db = factory()
    try:
        yield db
    finally:
        db.close()
