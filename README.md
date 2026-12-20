# VWatch Phase 0: field-test app

An Android app that sits in the ad bag, watches the street through the rear camera and counts:

- **OTS (opportunities to see):** people whose face is detected.
- **Viewers:** people facing the screen for at least 1 second.
- **Positive reactions:** viewers who smiled.
- **Male / female and age mix:** estimates from one small model that runs on the phone. Age bands: under 20, 20–29, 30–39, 40–49, 50+. People the model cannot judge (side-on, small or blurred faces) are counted but left unestimated.

It also logs battery, heat, frame rate and, during a session, roughly where the bag is (for the dashboard map). Phase 0 answers three questions before we build the full product:

1. How far away are faces detected?
2. Does the phone survive a 4-hour shift in a closed bag?
3. How often is one person split into two tracks and counted twice?

There is no emotion model yet; emotion is limited to ML Kit's smile score.

The plan, R&D notes and the progress tracker are in the shared [VWatch plan doc](https://claude.ai/artifact/X46zRzvNf6uNsi7rGUxwE5).

The backend that receives bag uploads and serves the live dashboard is in [backend/](backend/README.md).

## Privacy by design

- Frames are processed in memory and released immediately. No photo, video or face crop is ever saved.
- The app uploads only the same anonymous numbers it logs, and only to the VWatch server. A newly installed release build registers itself there as a bag (see [Uploading](#uploading-to-the-server)); **Server → Turn off** stops all uploading.
- ML Kit's own usage reporting to Google is disconnected in the manifest, and ONNX Runtime's usage reporting is removed in the manifest and switched off in code, so the VWatch server is the only place data goes.
- Release builds talk to the server over HTTPS only. Debug builds also allow plain http, for a test server on a laptop.
- Logs hold only numbers: times, durations, head angles, face size in pixels, estimated distance, sharpness, smile score, male/female and age-band estimates, battery and heat. Nothing in them can identify a person who walks past.
- **Location is the bag's, not the passers-by's.** During a session the phone takes one rough location reading a minute (Wi-Fi and mobile towers, 50–100 m) and attaches it to that minute's records; there is no location tracking outside a session or in the background. Because it shows where the person carrying the bag went during their shift, tell bag carriers it is recorded. Denying the location permission turns it off; counting still works.
- The face model reads a small 96×96 face crop in memory and gives six numbers (how likely the face is male, and how likely each age band is); the crop is overwritten by the next face. Only the averaged result per person is kept.

## Build and install

Requirements: Android Studio (or JDK 17+ and the Android SDK), and a phone running Android 8.0 or newer.

```
./gradlew assembleDebug          # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug           # install on a USB-connected phone (USB debugging on)
./gradlew testDebugUnitTest      # counting-logic unit tests
```

Without a cable, copy `app-debug.apk` to the phone and open it. Allow installing from unknown sources when asked.

## Using the app

The top card shows live Viewers, OTS, view rate and smiles; below it, upload status (green = synced, amber = offline or waiting, red = key rejected) and battery with temperature (amber from 40 °C, red from 45 °C). The small grey panel is diagnostics for testers.

| Control | What it does |
| --- | --- |
| Start / Stop session | Starts a new log folder. Stop writes `summary.txt`. Always stop a session before switching the phone off. |
| Lens | Switches between the widest rear camera and the main one. The app uses a separate ultra-wide camera if the phone lets apps open it, or zoom below 1x. Some phones (OnePlus) keep the ultra-wide for their own camera app; the screen then shows "wide unavailable, using main". |
| Server | Server address and this bag's key, with a connection test. **Turn off** stops uploading. See [Uploading](#uploading-to-the-server). |
| Calibrate | One adult stands facing the camera at a measured distance (default 2 m) and you tap Calibrate. Do this once per lens. Without it, distances are blank. |
| Bag mode | Black screen at minimum brightness with the preview off, to save power and heat. Analysis keeps running. **Long-press** to exit. |
| Share | Sends the last session's CSV files via any app (WhatsApp, email, Drive). |

Face boxes on the preview: **white** = not facing, **green** = facing, **yellow** = counted viewer. Boxes show only while the phone is upright. Counting works in any orientation, because the app follows gravity.

Each face is labelled with a person number (P1, P2…). ML Kit often gives a face a new ID between frames; the app joins a new ID to the face that was just lost at the same spot and size, so one person keeps one number. "ID fixes" on screen counts these joins.

**The screen must stay on.** Pressing the power button or leaving the app stops the camera. Turn on Android screen pinning (Settings → Security → App pinning) so the app can't be closed by accident in the bag.

## Field-test protocol

Run tests 1–3 with team members or paid volunteers only. Never film strangers for testing.

1. **Range test (daylight and after dusk, each lens).** A volunteer starts 8 m away facing the bag and walks slowly towards it. Note the distance where a box first appears. Repeat side-on (head turned about 30°).
2. **Walking test.** The wearer walks normally; a volunteer follows 2–3 m behind for 2 minutes, looking at the screen. One volunteer should give **one** track in `tracks.csv`. More tracks means the person was split and double counted.
3. **Heat test.** Run a 4-hour session in bag mode in a closed bag with the LCD on, outdoors in the afternoon. Power the phone from the bag's battery if possible, otherwise record the drain.
4. **Real crowd sessions.** Run 3–5 sessions of about 1 hour in different places and at different times of day. Wear the bag with its "Anonymous audience measurement" notice visible.
5. **LCD check (not the app).** Open one bag. Photograph the screen's driver board and its labels, the battery label and the ports. This decides how we sync with the ads later.

## Reading the results

Copy session folders off the phone. With a cable, they are in `Android/data/com.vwatch.audience/files/sessions/`. Or tap Share. Then run:

```
python tools/analyze_sessions.py path/to/sessions
```

It prints, for each session:

- OTS and viewers by hour
- Detection range (how far away each person was first seen)
- Track lengths, a proxy for double counting
- Sharpness, a proxy for motion blur
- Frame rate at the start and end, maximum battery temperature, worst thermal state and drain per hour
- A PASS/FAIL against the proposed Phase 0 gate: faces found at 3 m or more, and 4 hours without serious throttling.

### Log files

| File | One row per | Key columns |
| --- | --- | --- |
| `tracks.csv` | person-track, written when the face leaves | `duration_ms`, `facing_ms`, `is_viewer`, `positive_reaction`, `min_distance_m` (closest), `max_distance_m` (first seen), `mean_abs_yaw`, `mean_sharpness` |
| `health.csv` | 10 seconds | `battery_pct`, `battery_temp_c`, `thermal_status`, `thermal_headroom` (1.0 = throttling), `analysis_fps`, `avg_inference_ms`, `mean_luma` (light level) |

Both files end with `lat`, `lon` (4 decimals) and `location_accuracy_m`, empty when there was no usable reading.
| `summary.txt` | session | totals, average fps, battery drop per hour, worst thermal state |

## Uploading to the server

**Automatic (release builds).** Install the APK and open it: within a few seconds the phone registers itself and shows "Registered with the server as bag-05". Nothing to type. The server numbers bags in order (bag-01, bag-02, …) and names each after the phone model, e.g. "OnePlus AC2001 (auto)". Rename, disable or remove it from the dashboard (**Manage bags**, admin token); a removed bag keeps everything it counted. The same phone always gets the same bag back, even after a reinstall (until a factory reset). If the phone is offline on first launch it keeps trying every minute, and sessions recorded meanwhile wait to be uploaded.

This needs the server's enrolment code in the build: put `vwatch.enrollToken=<ENROLL_TOKEN>` in `local.properties` (never committed) before `gradlew assembleRelease`. The server address defaults to the live server; set `vwatch.serverUrl` to change it. Debug builds don't self-register unless `vwatch.debugServerUrl` is set, so test phones and the emulator never appear on the live server by accident.

**Manual.** On the server, `python -m app.manage create-device bag-01 "Bag 1"` prints a key once. In the app tap **Server**, enter the address and key, then **Save and test**. Leaving the key empty and saving switches back to automatic registration.

Sessions recorded while uploading is on are uploaded: finished tracks and a health sample every 10 s, sent every minute and when a session stops.

The status line shows `Upload bag-01: OK 14:05, 12 waiting`. Records wait in a queue on the phone until the server confirms them, so nothing is lost while the bag is offline; they go out when the network comes back. A batch the server refuses as malformed is set aside (shown as "batches refused") so it cannot block the rest. A wrong or disabled key stops uploading until the key is changed; the data waits.

Sessions recorded while uploading was turned off stay on the phone only (CSV files and Share still work as before).

## Tuning

All thresholds are in [Config.kt](app/src/main/java/com/vwatch/audience/Config.kt): frame rate (15 fps), facing angles (±20°), view dwell (1 s), track timeout (1.5 s), minimum face size and smile threshold. Change them after Phase 0 based on the data.

### Location

[LocationTracker.kt](app/src/main/java/com/vwatch/audience/LocationTracker.kt) runs only between **Start session** and **Stop session**. It asks Android for one reading a minute at "balanced power" accuracy, which uses Wi-Fi and mobile towers instead of keeping GPS on, so the extra heat and battery use are small next to the camera. It works indoors in malls, where GPS often fails. A reading is attached to records while it is under 5 minutes old and better than 500 m. An "approximate location" grant (about 2 km) is too rough, so the app asks for precise location. The diagnostics panel shows the last reading, e.g. `location ±40 m · 25 s ago · fused`.

The app asks for the permission once at start ("While using the app" is enough). If it was refused, allow it in **Settings → Apps → VWatch → Permissions → Location**.

### Heat and power

The phone works only as hard as it needs to ([FrameRateGovernor.kt](app/src/main/java/com/vwatch/audience/FrameRateGovernor.kt)):

| Situation | Frames analysed per second | Male/female and age model |
| --- | --- | --- |
| Faces in view | 15 | on |
| No face for 3 s ("idle") | 4, back to 15 on the next face | on |
| Phone warm (Android thermal status moderate, or its 10-second forecast near it) | 10 | on |
| Phone hot (severe) | 6 | paused |
| Critical or worse | 3 | paused |

- The camera itself is asked to run at 15 frames a second instead of 30, so it does not make frames that would be thrown away.
- The mode and target rate show in the diagnostics panel and in `health.csv` (`target_fps`, `rate_mode`); `analyze_sessions.py` reports the share of time in each.
- In the bag: charging while recording is the biggest heat source. Prefer a full battery, or a plain 5 V / 1 A charger with fast charging off; take the phone out of its case and keep it away from the LCD's own battery and board.

## Code map

| File | Role |
| --- | --- |
| `MainActivity.kt` | Camera setup, lens and orientation handling, sessions, bag mode, calibration, sharing |
| `FaceAnalyzer.kt` | ML Kit face detection on each frame (on device), sharpness and light level from the luma plane |
| `AudienceTracker.kt` | Turns detections into OTS, viewers and positive reactions; produces per-track summaries |
| `SessionLogger.kt` | CSV and summary writing, session totals; queues records for upload |
| `UploadFormat.kt` | Builds the JSON the server accepts; drops values it would refuse |
| `Outbox.kt` | Upload queue on disk: survives restarts and offline periods |
| `Uploader.kt` | Sends the queue to `POST /v1/ingest`; handles retries, wrong keys and refused batches |
| `DeviceHealth.kt` | Battery, temperature and Android thermal status |
| `OverlayView.kt` | Face boxes on the preview |
| `FaceAttributes.kt` | Runs the on-phone male/female and age model (`assets/face_model.onnx`) with ONNX Runtime |
| `ImageMath.kt` | Rotation mapping, sharpness maths and the face crop for the model (unit-tested) |

## Known limits in Phase 0

- ML Kit gives a new tracking ID when it loses a face, even briefly. The app joins the new ID to a face lost within 1.5 s at a similar place and size. Two different people who swap places that fast can be merged into one; someone who looks away for longer than 1.5 s counts again.
- Phantom faces on dark or blank scenes are ignored when their box has almost no detail (sharpness below 4). Check real faces' `mean_sharpness` in field logs before raising this.
- Distance is an estimate from face size. It assumes an adult face and needs calibration per lens and per phone model.
- "Facing the camera" is a proxy for looking at the ad. The 1-second dwell and ±20° limits are starting values.
- The smile score comes from ML Kit's built-in classifier. It works only on near-frontal faces.
- Male/female is an estimate of appearance, not of how anyone identifies. The app asks the model only about clear faces at least 40 px wide and within 25° of frontal, averages up to 5 readings per person, and gives an answer only when the average is clearly one way (below 0.30 or above 0.70). Everyone else is "not estimated". Accuracy per group and on small faces is in [tools/face/](tools/face/README.md) and in the plan doc.
- Age is harder than male/female: one frame picks the exact band 60% of the time (93% within one band), and people in their 30s and 40s are often placed a band younger. So age is reported as a crowd mix: each person's band probabilities are added up, which tracks the true mix within about 3 points on FairFace. Treat it as a rough mix of the crowd, not a per-person fact.

## Credits

The male/female and age model is trained on the [FairFace](https://github.com/joojs/fairface) dataset by Kärkkäinen and Joo, used under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). See [tools/face/README.md](tools/face/README.md).
