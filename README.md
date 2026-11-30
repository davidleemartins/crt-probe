# crt-probe

An Android app for testing whether a phone's Camera2 API can lock exposure and frame timing precisely enough to film CRT screens without the rolling dark band. It's the feasibility probe for an open-source CRT sync camera.

It is a test tool, not a camera app: plain UI, no filters, no looks.

> [!NOTE]
> The feasibility work is done. The real app built on these results is
> **[Beamlock: CRT Camera](https://github.com/davidleemartins/beamlock)**. crt-probe is kept for reference and
> for measuring new phones.

## Download and install

Every push to `main` builds a debug APK and publishes it here:

**https://github.com/davidleemartins/crt-probe/releases/latest/download/crt-probe.apk**

Install over USB with adb (works even when the phone blocks sideloading from the device itself):

```sh
adb install -r crt-probe.apk
```

`-r` lets a new build install over the old one. All builds are signed with the same
committed debug key (`keystore/debug.keystore`), so local and CI builds are interchangeable.
That key is public on purpose and must never be used for a store release.

## How it works

A CRT redraws top to bottom once per refresh period `T = 1/R`. If every camera frame lasts
exactly `k` refresh periods, every frame starts at the same point in the CRT's scan, so the
dark band stops moving.

- **k (refreshes per frame):** automatic `k = round(R / 30)`, raised if needed to respect the
  camera's minimum frame duration for the preview + recorder streams. 60.15 Hz → k = 2 →
  30.075 fps; 50 Hz → k = 2 → 25 fps; 70.09 Hz → k = 2 (35 fps) if the camera allows it,
  otherwise k = 3 (23.4 fps). You can force k to test what the camera does.
- **Exposure:** one refresh period (`1/R`) by default, or a whole number of periods.
- AE and AF are off; white balance can be locked; stabilization is turned off.

## The tests

| Button | What it does |
| --- | --- |
| Debug testing | Runs the current diagnostic step: High-speed band calibration at the entered refresh rate (about 40 s). |
| High-speed band calibration | Fixed 120 fps mode, one frame per CRT refresh. Sweeps the band across the screen to find the screen area, measures drift at two frame lengths to find zero drift, mixes two of the camera's frame-length steps in a repeating pattern so the average drift is zero, parks the band edge 30% down the screen with nudges and holds it for 5 s, then records 8 s at the sync exposure. Uses the CRT itself as the timing reference; the calibration is recorded too. |
| Calibrate lock | Adjusts the request until the real frame interval (from timestamps) equals k × refresh period, mixing two of the camera's step sizes in a 20-frame pattern if needed. Later tests at that rate use it. |
| High-speed test (preview) | Switches to the 120/240 fps mode and checks whether manual exposure and frame duration are honored there. The preview stream only receives every 2nd or 4th frame in this mode. |
| High-speed recording test | Records four 5 s clips in the high-speed mode with manual timing, then checks both the camera's frame timestamps and the timestamps stored in each MP4 to find the true sensor rate. |
| Apply | Sends the current settings to the camera (preview only). |
| Run test (300) | Skips 20 frames, then logs 300 frames: requested vs reported exposure and frame duration, timestamp intervals (mean, std dev, min, max), effective fps, and the predicted band cycle. |
| Run all presets | Runs the 300-frame test at 50, 59.94, 60, 60.15, 70.09, 75 and 85 Hz with automatic k, then prints a table. |
| Phase nudge | Sends one frame that is longer by the nudge amount (default +500 µs) and reports which frame it landed on and how big the shift was. This is the mechanism a full app would use to park the band off screen. |
| Record 10 s | Records 1920×1080 H.264 at the current settings to `Movies/crt-probe/` and logs frame timing during the recording. |
| Share summary | Shares the full text summary. |

### What a pass looks like

1. Reported frame duration within a few µs of the request (e.g. 33250.2 µs, not 33333.3).
2. Timestamp std dev small (under ~50 µs).
3. Phase nudge landing on the reported frame with roughly the requested shift.
4. On a real CRT at the right refresh rate, the band holds still. Enter a rate 0.05 Hz off
   and it should crawl through the picture about once every 20 s (1 / error).

"Predicted band cycle" is measured against the refresh rate you entered. If the CRT's real
rate is different, the band also drifts by that difference.

## Results files

Each app launch is a session. Files are written to both:

- `Download/crt-probe/<session>/`
- `Android/data/io.github.davidleemartins.crtprobe/files/results/<session>/`

Files: `characteristics.txt`, `summary.txt`, and one `frames-<test>.csv` per test
(frame number, timestamp, interval, exposure, frame duration, ISO, rolling shutter skew, tag).

Pull them with:

```sh
adb pull /sdcard/Download/crt-probe/
```

## Building

Requires JDK 17+ and the Android SDK (platform 36).

```sh
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The timing math lives in `Timing.kt` (plain Kotlin) and is covered by unit tests in
`app/src/test`.

## Notes

- Uses rear camera ID 0 and a 1920×1080 preview + recorder session.
- The preview rotation assumes the usual 90° sensor orientation. If the preview looks
  rotated, the timing results are still valid.
- Tested target: Fairphone 6 (Camera2 hardware level FULL, MANUAL_SENSOR).

## License

GPL-3.0. See [LICENSE](LICENSE).
