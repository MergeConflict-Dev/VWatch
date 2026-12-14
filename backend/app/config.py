import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    database_url: str
    #: Manages devices (create, rotate keys, disable). Keep private.
    admin_token: str
    #: Read-only access to stats and the dashboard. Share with partners and clients.
    read_token: str
    #: A bag counts as online if it uploaded within this many seconds.
    online_window_s: int = 300


MIN_TOKEN_LENGTH = 16


def load_settings() -> Settings:
    settings = Settings(
        database_url=os.getenv("DATABASE_URL", "sqlite:///./vwatch.db"),
        admin_token=os.getenv("ADMIN_TOKEN", ""),
        read_token=os.getenv("READ_TOKEN", ""),
        online_window_s=int(os.getenv("ONLINE_WINDOW_S", "300")),
    )
    validate(settings)
    return settings


def validate(settings: Settings) -> None:
    for name in ("admin_token", "read_token"):
        if len(getattr(settings, name)) < MIN_TOKEN_LENGTH:
            raise RuntimeError(
                f"{name.upper()} must be set to at least {MIN_TOKEN_LENGTH} characters "
                "(generate one with: python -c \"import secrets; print(secrets.token_urlsafe(32))\")"
            )
    if settings.admin_token == settings.read_token:
        raise RuntimeError("ADMIN_TOKEN and READ_TOKEN must be different")
