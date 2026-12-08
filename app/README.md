# PoleCheck — prototype

A phone app for field workers to inspect a utility pole: measure its tilt with the camera and gravity sensor, record defects, and log it on a map. It works offline.

It's a **plain React Native CLI project** (RN 0.88, New Architecture, no Expo). It's built for Android first. The iOS project exists but the gravity sensor module has only been written for Android so far.

## Build and install on an Android phone

You need Android Studio, which provides the SDK and its own JDK 21. Use its bundled JDK, not the system Java 25.

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd D:\MobileLidar\app\android        # capital D: (lowercase trips a Metro bug on Windows)
.\gradlew.bat assembleRelease -PreactNativeArchitectures=arm64-v8a
adb install -r app\build\outputs\apk\release\app-release.apk
```

The release APK is a standalone app: it runs without a PC and without Wi-Fi. It's signed with the debug key, which is fine for installing directly on your own phones but not for the Play Store.

For development with hot reload, connect the phone by USB and run `npm start` and then `npm run android`.

**Keep the project path short.** React Native's C++ build fails when a file path goes over Windows' 260-character limit, which is why the project lives in `D:\MobileLidar\app`.

## Enabling the map

The Google Maps SDK crashes the app if it has no API key, so the Map tab shows a plain list until you add one:

1. In Google Cloud Console, create an API key and enable **Maps SDK for Android**.
2. Add `MAPS_API_KEY=your_key` to `android/gradle.properties`.
3. Set `MAPS_ENABLED = true` in `src/lib/config.js`, then rebuild.

## App icon

`assets/icon.svg` is the source design: a pole leaning off the cyan plumb line, with an orange wedge marking the tilt angle. Android uses it in three forms:
- **Adaptive icon (Android 8+):** vector drawables in `res/drawable/ic_launcher_{background,foreground,monochrome}.xml`. The monochrome layer is what Android 13+ themed icons use.
- **Legacy PNGs:** `res/mipmap-*/ic_launcher*.png`, for older launchers.
- **Play Store:** `assets/icon-512.png`.

If you change the SVG, update the vector drawables to match and re-render the PNGs.

## How an inspection works

1. **Inspect → Start inspection.** The camera shows a **cyan dashed plumb line** (true vertical) from the gravity sensor. Keep the pole in the centre of the frame.
2. Take the photo, then tap the pole's **base** and then its **top**. The app shows the pole's apparent tilt.
3. **Add a side view:** walk about 90° around the pole and shoot again. The two views combine into the true lean.
4. Tick the defects you see, then save. The record keeps the GPS fix, the photos, the raw gravity readings and your marks.
5. **Records** lets you export CSV or GeoJSON through the Android share sheet.

## Video tab: live AI measurement video

A native CameraX pipeline (`android/.../measure/`) draws the measurements into **both the preview and the recording**: pole box, axis, plumb line, tilt, GPS, time and pole ID. Videos save to Gallery → Movies/PoleCheck.

Pole detection uses a zero-shot YOLO-World model that has to be exported once on a PC (see `../ml/export_pole_model.py`). Until then the tab shows "AI model not installed".

## 3D tab: phone point clouds

`android/.../scan/` uses **ARCore raw depth** to build a coloured point cloud live while you walk around **any object**: a pole, transformer, vehicle, equipment or a room. It saves `.pcd` (PCL), `.ply` and `.json` metadata to the app's storage, and has an in-app viewer (drag to rotate, pinch to zoom, 1 m grid) with a share button.

- Clouds are metric, Z-up, with the origin where the scan started. GPS goes in the metadata.
- Uses ARCore's **full** depth image (dense), with an edge filter that removes flying pixels at object boundaries. Range is limited to 0.2–5 m.
- Points are merged into 1 cm voxels, so repeated passes over the same spot don't create duplicates. There's a cap of 2.5 M points.
- Depth is only reliable within about 5–8 m, so the top of a tall pole will be sparse. Wires won't be captured.
- Phones without ARCore Depth fall back to sparse feature points.

## Code map

| Path | What it does |
|---|---|
| `src/lib/tilt.js` | Tilt geometry with perspective correction. Pure functions, run `npm run test:tilt` |
| `src/lib/config.js` | Defect list, pole types, risk thresholds (**placeholders**), map flag |
| `src/lib/ai.js` | Hook for automatic defect detection (empty for now) |
| `specs/NativeGravity.ts` + `android/.../gravity/*.kt` | The app's own Turbo Native Module for the Android gravity sensor |
| `src/sensors.js` | Gravity polling and GPS (`@react-native-community/geolocation`) |
| `src/store.js` | AsyncStorage records, photo files (`@dr.pogodin/react-native-fs`), export (`react-native-share`) |
| `src/components/LiveCamera.js` | Camera (`react-native-vision-camera` v5) with the plumb-line overlay |
| `src/screens/*` | Inspect / Map / Records screens |

## Known limitations

- No AI yet. Defects are labelled by hand, and every saved record becomes training data.
- The camera's field of view is assumed, not calibrated (`CAMERA_LONG_FOV_DEG`).
- Accuracy hasn't been checked in the field. Compare against poles whose tilt you already know from LiDAR or survey readings.
- iOS needs a Swift version of the gravity module (CoreMotion) before it will work.
- No backend sync, login or tamper-proofing yet.
