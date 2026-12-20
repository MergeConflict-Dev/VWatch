# VWatch backend and dashboard

A small web service that:

- receives anonymous audience counts from the ad bags,
- stores them in Postgres,
- serves a live dashboard for the team, and later for clients.

It stores no images and no face data: only times, durations, counts, estimated distances and device health.

| Piece | What it is |
| --- | --- |
| API | FastAPI, in `app/` |
| Database | Postgres in production, SQLite for local development |
| Dashboard | One HTML page at `/`, refreshed every 30 s, no external libraries |
| Simulator | `scripts/simulate_bags.py`, fake bags for demos before real bags exist |

## Access model

| Credential | Who has it | What it allows |
| --- | --- | --- |
| `ADMIN_TOKEN` | Founders only | Register, rename, disable and remove bags, rotate keys; can also read stats |
| `READ_TOKEN` | Partner, later clients | Dashboard and stats only |
| `ENROLL_TOKEN` (optional) | Built into the release APK | Register a new bag and get its key ([self-registration](#self-registration)) |
| Device API key | One per bag, stored in the bag's app | Upload data for that bag only |

Device keys look like `bag-001.<secret>`. The server keeps only a SHA-256 hash, so a lost key can't be recovered. Issue a new one with `rotate-key`; the old key stops working immediately.

## Run locally (no Docker)

```
cd backend
python -m venv .venv
.venv/Scripts/activate            # Windows;  source .venv/bin/activate on Mac/Linux
pip install -r requirements-dev.txt

# Each token: at least 16 characters, and the two must differ.
set ADMIN_TOKEN=...               # export ADMIN_TOKEN=... on Mac/Linux
set READ_TOKEN=...
uvicorn app.main:create_app --factory --reload
```

Then:

1. Open http://localhost:8000 and enter the read token.
2. Fill it with fake data: `python scripts/simulate_bags.py --admin-token <ADMIN_TOKEN> --bags 3 --backfill-hours 36 --live`
3. The API reference is at http://localhost:8000/docs.

Without `DATABASE_URL` the data goes to `vwatch.db` (SQLite) in the current folder.

## Run with Docker (production layout)

```
cd backend
cp .env.example .env              # then replace every value in .env
docker compose up -d --build
docker compose exec api python -m app.manage create-device bag-001 "Bag 1"
```

This runs Postgres (data kept in the `pgdata` volume) and the API on port 8000.

For a public server add HTTPS with the production add-on, which puts Caddy in front of the API and
gets Let's Encrypt certificates by itself (set `VWATCH_HOSTS` in `.env` first):

```
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
```

On a fresh Debian VM, copy this folder to `/opt/vwatch/backend` and run `sudo sh deploy/setup-vm.sh` first:
it installs Docker, adds 1 GB of swap and a nightly `pg_dump` backup (`deploy/backup.sh`, kept 14 days in `backups/`).

## Current deployment

| | |
| --- | --- |
| Address | https://35-208-93-0.sslip.io (dashboard at `/`) |
| Google Cloud | project `mergeconflict-vwatch` (organisation mergeconflict.co.in), VM `vwatch`, `e2-micro`, `us-central1-a` |
| IP | static `35.208.93.0` (`vwatch-ip`, standard tier) |
| Cost | VM and 30 GB disk in the free tier; the static IP is about $3.60 a month. Budget alert "VWatch monthly" at ₹500. |
| Secrets | `backend/.env.production` on the deploying laptop (git-ignored) and `/opt/vwatch/backend/.env` on the VM |
| Firewall | 80/443 open; SSH only through Google IAP; the API port is not published |

Common tasks (from a machine with `gcloud` signed in):

```
# shell on the server
gcloud compute ssh vwatch --zone us-central1-a --project mergeconflict-vwatch --tunnel-through-iap
cd /opt/vwatch/backend
alias dc='sudo docker compose -f docker-compose.yml -f docker-compose.prod.yml'

dc exec api python -m app.manage create-device bag-01 "Bag 1"   # prints the bag key once
dc exec api python -m app.manage list-devices
dc logs --tail 50 api
dc up -d --build                                                  # after copying new code
```

To use `vwatch.mergeconflict.co.in` instead: add an `A` record `vwatch` → `35.208.93.0` at the domain's DNS
(GoDaddy), then set `VWATCH_HOSTS=vwatch.mergeconflict.co.in, 35-208-93-0.sslip.io` in the VM's `.env`
and run `dc up -d`. Keep the sslip.io name until every bag has been switched to the new address.

## Manage bags

**From the dashboard.** In the Bags card tap **Manage bags** and enter the admin token. The token is kept only until the tab is closed, and is never stored with the shared read token. Anyone with only the read token can't change anything. Each bag then gets three buttons:

- **Rename.** Changes the name shown in the dashboard, the bag filter and PDF reports. The bag ID stays the same.
- **Disable / Enable.** A disabled bag can no longer upload, and the same phone can't register again. Its counts stay in every total. Enabling it again lets it upload; the phone resumes the next time its app is opened. Use this for a lost, stolen or returned phone.
- **Remove.** The bag leaves the bag list and can no longer upload or register again. **Nothing it counted is deleted:** totals, charts, the map and PDF reports stay the same. You can still pick it in the bag filter, under "Removed bags", to see its history. A note under the table says how much of the period's total came from removed bags. Removed bags are listed with a **Restore** button while managing. Use this for bags that are retired or were only for testing.

Bags and their counts are never deleted, from the dashboard, the command line or the API. Bag IDs are never reused.

**From the command line** (on the server: `dc exec api python -m app.manage ...`):

```
python -m app.manage create-device bag-001 "Bag 1, Koramangala team"   # prints the key once
python -m app.manage rotate-key bag-001
python -m app.manage list-devices
python -m app.manage disable bag-001          # enable bag-001 undoes it
python -m app.manage remove bag-001           # restore bag-001 undoes it; counts are kept
```

**Over HTTP**, with the admin token:

```
PATCH /v1/admin/devices/bag-001   {"active": false}  ·  {"removed": true}  ·  {"name": "Bag 1, Koramangala team"}
```

`{"removed": false}` restores a removed bag. `{"active": true}` on a removed bag is refused (409); restore it instead.

### Self-registration

With `ENROLL_TOKEN` set, a newly installed app registers itself: `POST /v1/enroll` with `Authorization: Bearer <ENROLL_TOKEN>` and `{"install_id": "<sha-256 hex>", "model": "OnePlus AC2001"}` returns a bag key like the admin route. The bag gets the next free `bag-NN` and the name "<model> (auto)". The install ID is a hash of the phone's per-app Android ID, so the same phone always gets the same bag back, with a new key.

The enrolment code is built into the APK, so treat it as semi-public. Limits on what a leaked code can do:

- At most `MAX_AUTO_DEVICES` (default 100) self-registered bags; after that registration answers 429.
- A disabled or removed bag cannot re-register (403). Restore or enable it to let the phone back in.
- To stop all new registrations, change or remove `ENROLL_TOKEN` and restart. Bags already registered keep working; the next APK needs the new code.

## Upload contract (for the Android app)

```
POST /v1/ingest
Authorization: Bearer bag-001.<secret>
Content-Type: application/json

{
  "tracks": [
    {"session_id": "20261214_101500", "track_id": 42,
     "start_ms": 1797150000000, "end_ms": 1797150003200, "facing_ms": 1800,
     "is_viewer": true, "positive_reaction": false,
     "min_distance_m": 1.4, "max_distance_m": 4.2, "mean_abs_yaw": 11.5,
     "mean_sharpness": 182.0, "lens": "wide", "gender": "female", "age_band": "20_29",
     "lat": 12.9975, "lon": 77.6959}
  ],
  "health": [
    {"session_id": "20261214_101500", "time_ms": 1797150010000, "battery_pct": 81, "charging": false,
     "battery_temp_c": 37.2, "thermal_status": "light", "thermal_headroom": 0.62,
     "fps": 14.6, "mean_luma": 118.0, "lat": 12.9975, "lon": 77.6959}
  ]
}
```

- **Fields** match the columns of the app's `tracks.csv` and `health.csv`. Times are epoch milliseconds.
- **`gender`** is `"male"`, `"female"` or `null` (the phone could not estimate it). **`age_band`** is `"under_20"`, `"20_29"`, `"30_39"`, `"40_49"`, `"50_plus"` or `null`. Older app versions leave them out, which counts as `null`.
- **`lat` / `lon`** are where the bag was (the phone's latest reading, 4 decimals), sent together or not at all. Missing means no usable reading (or an older app).
- **Retries are safe.** A track is identified by bag + `session_id` + `track_id`, and a health sample by bag + `time_ms`. Re-sent rows are skipped, so the app should keep a batch until it gets a 200.
- **Response:** `{"accepted_tracks", "duplicate_tracks", "accepted_health"}`.
- **Limits:** up to 5,000 tracks and 2,000 health samples per request.
- **Errors:** 401 means a bad key, 403 a disabled bag, and 422 invalid data (for example, a phone clock that was never set).

## Stats API (what the dashboard uses)

All need the read or admin token. Times are epoch milliseconds.

| Endpoint | Returns |
| --- | --- |
| `GET /v1/stats/summary?from_ms&to_ms[&device_id]` | OTS, viewers, view rate, positive reactions, average attention, bags reporting, male/female OTS and viewers, and OTS and viewers per age band |
| `GET /v1/stats/timeseries?from_ms&to_ms&bucket=15m\|1h\|1d&tz_offset_min=330[&device_id]` | Counts per bucket, aligned to local time (IST by default), empty buckets included |
| `GET /v1/stats/places?from_ms&to_ms[&device_id]` | People counted and time spent per map square of 0.001° (about 110 m), busiest first; plus how many people had a location. Time spent comes from health samples (10 s each) |
| `GET /v1/stats/bags?from_ms&to_ms` | Each bag's online status, battery, temperature, heat state, frame rate and counts |

A track is counted in the period in which it started.

## Share the dashboard

Send your partner the URL and the read token. You can also send a link that opens directly:

```
https://your-server/#token=<READ_TOKEN>
```

The part after `#` never reaches the server, but anyone holding the link can open the dashboard, so share it privately. To revoke access, change `READ_TOKEN` and restart the service.

**Map.** "Where people saw the bag" shows each ~100 m area the bags reported from during sessions: orange circles sized by opportunities to see, grey dots where a bag passed and nobody was counted. Hover a circle for its numbers. The **Top places** table under it lists the ten busiest areas, with time spent there and opportunities per hour (shown once a bag spent at least 10 minutes there), so places can be compared fairly; click a row to find it on the map. The map library ([Leaflet](https://leafletjs.com), BSD licence) is served by the backend from `app/static/vendor/`; the street tiles come from OpenStreetMap. Their free tile service suits light internal use. For a client-facing dashboard with many viewers, switch the tile URL in `dashboard.html` to a paid provider.

**Export PDF** (next to the filters) saves the current view as an A4 report through the browser's print dialog: choose "Save as PDF". It has the period, bag and time it was made at the top, then the totals, gender and age, the chart, the full table, the map with top places and the bag list, always in light colours. The file is named after the period, e.g. `VWatch report 2026-12-01 to 2026-12-16.pdf`. Ctrl+P gives the same layout. It works on phones too: Chrome opens its print screen, where you pick Save as PDF.

## Tests

```
pytest                                                             # SQLite
TEST_DATABASE_URL=postgresql+psycopg://user:pass@host:5432/db pytest  # Postgres (drops its tables)
```

The suite covers:

- Authentication for each credential
- Safe retries and rejection of invalid data
- Large batches
- Bag status
- Summary maths
- Local-time hourly and daily buckets

## Not done yet

- **Schema migrations:** tables are created on start, and columns added since the first release (listed in `ADDED_COLUMNS` in [app/db.py](app/db.py)) are added to an existing database on start. Move to Alembic once changes go beyond adding nullable columns.
- **Client-specific dashboards and per-client tokens:** for later, when there are clients.
