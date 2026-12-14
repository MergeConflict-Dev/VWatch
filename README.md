# VWatch Phase 0: field-test app

An Android app that sits in the ad bag, watches the street through the rear camera and counts:

- **OTS (opportunities to see):** people whose face is detected.
- **Viewers:** people facing the screen for at least 1 second.
- **Positive reactions:** viewers who smiled.

It also logs battery, heat and frame rate. Phase 0 answers three questions before we build the full product:

1. How far away are faces detected?
2. Does the phone survive a 4-hour shift in a closed bag?
3. How often is one person split into two tracks and counted twice?

There is no gender, age or emotion model yet; those come in Phase 2.

The plan, R&D notes and the progress tracker are in the shared [VWatch plan doc](https://claude.ai/artifact/X46zRzvNf6uNsi7rGUxwE5).

The backend that receives bag uploads and serves the live dashboard is in [backend/](backend/README.md).

## Privacy by design

- Frames are processed in memory and released immediately. No photo, video or face crop is ever saved.
- The app has **no internet permission**. The build removes the network permissions that libraries would otherwise add. It cannot send anything anywhere.
- Logs hold only numbers: times, durations, head angles, face size in pixels, estimated distance, sharpness, smile score, battery and heat. Nothing in them can identify a person.
- Logs leave the phone only when a tester taps **Share logs**.

## Build and install

Requirements: Android Studio (or JDK 17+ and the Android SDK), and a phone running Android 8.0 or newer.

```
./gradlew assembleDebug          # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug           # install on a USB-connected phone (USB debugging on)
./gradlew testDebugUnitTest      # counting-logic unit tests
```

Without a cable, copy `app-debug.apk` to the phone and open it. Allow installing from unknown sources when asked.

## Using the app

| Control | What it does |
| --- | --- |
| Start / Stop session | Starts a new log folder. Stop writes `summary.txt`. Always stop a session before switching the phone off. |
| Lens | Switches between ultra-wide and main camera. Ultra-wide works only on phones whose back camera supports zoom below 1x; otherwise the screen shows "wide unavailable". |
| Calibrate | One adult stands facing the camera at a measured distance (default 2 m) and you tap Calibrate. Do this once per lens. Without it, distances are blank. |
| Bag mode | Black screen at minimum brightness with the preview off, to save power and heat. Analysis keeps running. **Long-press** to exit. |
| Share logs | Sends the last session's CSV files via any app (WhatsApp, email, Drive). |

Face boxes on the preview: **white** = not facing, **green** = facing, **yellow** = counted viewer. Boxes show only while the phone is upright. Counting works in any orientation, because the app follows gravity.

**The screen must stay on.** Pressing the power button or leaving the app stops the camera. Turn on Android screen pinning (Settings → Security → App pinning) so the app can't be closed by accident in the bag.

## Field-test protocol

Run tests 1–3 with team members or paid volunteers only. Never film strangers for testing.

1. **Range test (daylight and after dusk, each lens).** A volunteer starts 8 m away facing the bag and walks slowly towards it. Note the distance where a box first appears. Repeat side-on (head turned about 30°).
2. **Walking test.** The wearer walks normally; a volunteer follows 2–3 m behind for 2 minutes, looking at the screen. One volunteer should give **one** track in `tracks.csv`. More tracks means the person was split and double counted.
3. **Heat test.** Run a 4-hour session in bag mode in a closed bag with the LCD on, outdoors in the afternoon. Power the phone from the bag's battery if possible, otherwise record the drain.
4. **Real crowd sessions.** Run 3–5 sessions of about 1 hour in different places and at different times of day. Wear the bag with its "Anonymous audience measurement" notice visible.
5. **LCD check (not the app).** Open one bag. Photograph the screen's driver board and its labels, the battery label and the ports. This decides how we sync with the ads later.

## Reading the results

Copy session folders off the phone. With a cable, they are in `Android/data/com.vwatch.audience/files/sessions/`. Or use Share logs. Then run:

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
| `summary.txt` | session | totals, average fps, battery drop per hour, worst thermal state |

## Tuning

All thresholds are in [Config.kt](app/src/main/java/com/vwatch/audience/Config.kt): frame rate (15 fps), facing angles (±20°), view dwell (1 s), track timeout (1.5 s), minimum face size and smile threshold. Change them after Phase 0 based on the data.

## Code map

| File | Role |
| --- | --- |
| `MainActivity.kt` | Camera setup, lens and orientation handling, sessions, bag mode, calibration, sharing |
| `FaceAnalyzer.kt` | ML Kit face detection on each frame (on device), sharpness and light level from the luma plane |
| `AudienceTracker.kt` | Turns detections into OTS, viewers and positive reactions; produces per-track summaries |
| `SessionLogger.kt` | CSV and summary writing, session totals |
| `DeviceHealth.kt` | Battery, temperature and Android thermal status |
| `OverlayView.kt` | Face boxes on the preview |
| `ImageMath.kt` | Rotation mapping and sharpness maths (unit-tested) |

## Known limits in Phase 0

- ML Kit gives a new tracking ID when it loses a face, even briefly. This splits one person into two tracks. Phase 0 measures how often it happens; Phase 1 adds re-identification held only in memory.
- Distance is an estimate from face size. It assumes an adult face and needs calibration per lens and per phone model.
- "Facing the camera" is a proxy for looking at the ad. The 1-second dwell and ±20° limits are starting values.
- The smile score comes from ML Kit's built-in classifier. It works only on near-frontal faces.
