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
    #: Built into the app so a phone can register itself as a new bag. Empty = self-registration off.
    enroll_token: str = ""
    #: Most bags that may register themselves; a leaked enrolment code can't flood the server.
    max_auto_devices: int = 100


MIN_TOKEN_LENGTH = 16


def load_settings() -> Settings:
    settings = Settings(
        database_url=os.getenv("DATABASE_URL", "sqlite:///./vwatch.db"),
        admin_token=os.getenv("ADMIN_TOKEN", ""),
        read_token=os.getenv("READ_TOKEN", ""),
        online_window_s=int(os.getenv("ONLINE_WINDOW_S", "300")),
        enroll_token=os.getenv("ENROLL_TOKEN", ""),
        max_auto_devices=int(os.getenv("MAX_AUTO_DEVICES", "100")),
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
    if settings.enroll_token:
        if len(settings.enroll_token) < MIN_TOKEN_LENGTH:
            raise RuntimeError(f"ENROLL_TOKEN must be at least {MIN_TOKEN_LENGTH} characters, or empty")
        if settings.enroll_token in (settings.admin_token, settings.read_token):
            raise RuntimeError("ENROLL_TOKEN must differ from ADMIN_TOKEN and READ_TOKEN")
