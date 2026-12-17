"""
Command-line device management, run against the same database as the API.

    python -m app.manage create-device bag-001 "Bag 1, Koramangala team"
    python -m app.manage rotate-key bag-001
    python -m app.manage list-devices
    python -m app.manage disable bag-001      (stops uploads, keeps its counts; enable undoes it)
    python -m app.manage delete-device bag-001 --yes   (removes the bag and all its counts)
"""
import argparse
import os
import sys
from datetime import datetime, timezone

from . import services
from .db import Base, make_engine, make_session_factory
from .models import Device


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m app.manage")
    sub = parser.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("create-device", help="register a bag and print its API key")
    c.add_argument("device_id")
    c.add_argument("name")
    r = sub.add_parser("rotate-key", help="issue a new API key for a bag")
    r.add_argument("device_id")
    sub.add_parser("list-devices")
    for name, text in (("disable", "stop a bag uploading; its counts are kept"),
                       ("enable", "let a disabled bag upload again")):
        sub.add_parser(name, help=text).add_argument("device_id")
    d = sub.add_parser("delete-device", help="remove a bag and all its counts (cannot be undone)")
    d.add_argument("device_id")
    d.add_argument("--yes", action="store_true", help="confirm: really delete the bag and its counts")
    args = parser.parse_args(argv)

    engine = make_engine(os.getenv("DATABASE_URL", "sqlite:///./vwatch.db"))
    Base.metadata.create_all(engine)
    db = make_session_factory(engine)()
    try:
        if args.cmd == "create-device":
            try:
                out = services.create_device(db, args.device_id, args.name)
            except services.DeviceExists:
                print(f"Device {args.device_id} already exists; use rotate-key for a new key.", file=sys.stderr)
                return 1
            print(f"Created {out.device_id}. API key (shown once):\n{out.api_key}")
        elif args.cmd == "rotate-key":
            device = db.get(Device, args.device_id)
            if device is None:
                print(f"No device {args.device_id}", file=sys.stderr)
                return 1
            print(f"New API key for {device.id} (old key no longer works):\n{services.rotate_key(db, device).api_key}")
        elif args.cmd in ("disable", "enable", "delete-device"):
            device = db.get(Device, args.device_id)
            if device is None:
                print(f"No device {args.device_id}", file=sys.stderr)
                return 1
            if args.cmd == "delete-device":
                if not args.yes:
                    print(f"This removes {device.id} ({device.name}) and all its counts, for every date. "
                          "It cannot be undone. Run again with --yes to do it, or use disable to keep the counts.",
                          file=sys.stderr)
                    return 1
                out = services.delete_device(db, device)
                print(f"Deleted {out.device_id}: {out.tracks_deleted} people counts and "
                      f"{out.health_deleted} health samples removed.")
            else:
                device.active = args.cmd == "enable"
                db.commit()
                print(f"{device.id} {'enabled' if device.active else 'disabled'}.")
        else:
            for d in db.query(Device).order_by(Device.id):
                seen = (datetime.fromtimestamp(d.last_seen_ms / 1000, tz=timezone.utc).strftime("%Y-%m-%d %H:%M UTC")
                        if d.last_seen_ms else "never")
                print(f"{d.id:<20} {'active' if d.active else 'disabled':<9} last upload {seen:<20} {d.name}")
        return 0
    finally:
        db.close()


if __name__ == "__main__":
    sys.exit(main())
