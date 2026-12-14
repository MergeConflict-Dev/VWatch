"""Device API keys and dashboard tokens."""
import hashlib
import hmac
import secrets


def new_device_key(device_id: str) -> tuple[str, str]:
    """Returns (api_key, key_hash). The key is '<device_id>.<secret>'; only the hash is stored."""
    secret = secrets.token_urlsafe(32)
    return f"{device_id}.{secret}", hash_secret(secret)


def hash_secret(secret: str) -> str:
    return hashlib.sha256(secret.encode()).hexdigest()


def split_device_key(api_key: str) -> tuple[str, str] | None:
    device_id, sep, secret = api_key.partition(".")
    if not sep or not device_id or not secret:
        return None
    return device_id, secret


def key_matches(secret: str, key_hash: str) -> bool:
    return hmac.compare_digest(hash_secret(secret), key_hash)


def token_matches(given: str, expected: str) -> bool:
    return bool(expected) and hmac.compare_digest(given.encode(), expected.encode())
