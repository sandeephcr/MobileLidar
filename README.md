# PoleCheck

PoleCheck is an Android app for inspecting utility poles in the field. A worker can measure how far a pole leans, using the camera and the gravity sensor, record any defects, and pin the pole on a map. The app works offline.

The repo also holds the scripts that build the app's pole-detection model, and a PC pipeline that turns a phone video into a 3D point cloud of a pole.

## Repository layout

| Folder | What it holds |
|---|---|
| `app/` | The React Native 0.88 app (Android first). Details in [app/README.md](app/README.md). |
| `ml/export_pole_model.py` | Builds the pole detector model (`pole_detector.onnx`) and copies it into the app. |
| `ml/photogrammetry/` | `process_video.ps1` turns a phone video into a point cloud (uses COLMAP). `render_preview.mjs` renders preview images of the result. |

Large tools, model weights and generated output are deliberately left out of git. See [Not in this repo](#not-in-this-repo).

## Set up the app

You need [Android Studio](https://developer.android.com/studio), which includes the Android SDK and JDK 21; [Node.js 22 or newer](https://nodejs.org); and git.

**Clone to a short path.** The Android C++ build fails on Windows when a file path goes over 260 characters.

```powershell
git clone https://github.com/sandeephcr/MobileLidar.git D:\MobileLidar
cd D:\MobileLidar\app
npm install
```

Build the release APK and install it on a phone connected by USB:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"   # use Android Studio's JDK, not a system Java
cd D:\MobileLidar\app\android
.\gradlew.bat assembleRelease -PreactNativeArchitectures=arm64-v8a
adb install -r app\build\outputs\apk\release\app-release.apk
```

The APK runs on the phone by itself, with no PC or Wi-Fi. For development with live reload, run `npm start` in one terminal and `npm run android` in another.

The repo already contains the models the app runs (in `app/android/app/src/main/assets/models/`), so nothing else is needed to build it.

The Map tab shows a plain list until you add a Google Maps API key. To turn the map on, follow [Enabling the map](app/README.md#enabling-the-map). Never commit the key.

## Optional: rebuild the pole detector model

You only need this to change what the detector looks for, such as its text prompts. Install [uv](https://docs.astral.sh/uv/) first (`winget install astral-sh.uv`), then:

```powershell
cd D:\MobileLidar\ml
uv venv --python 3.12 .venv
uv pip install --python .venv\Scripts\python.exe torch torchvision --index-url https://download.pytorch.org/whl/cpu
uv pip install --python .venv\Scripts\python.exe ultralytics onnx onnxslim
.venv\Scripts\python.exe export_pole_model.py
```

The YOLO-World and CLIP weights download automatically on the first run. The script writes the new model into the app's assets. Rebuild the app afterwards.

## Optional: photogrammetry (phone video to point cloud)

This needs an NVIDIA GPU, plus two tools that you download yourself and unzip into these exact folders:

- [COLMAP](https://github.com/colmap/colmap/releases) (the CUDA build) into `ml\tools\colmap\`
- [ffmpeg](https://www.gyan.dev/ffmpeg/builds/) (the essentials build) into `ml\tools\ffmpeg\`

Then:

```powershell
cd D:\MobileLidar\ml\photogrammetry
.\process_video.ps1 -Video C:\path\to\video.mp4    # or -FromPhone, which needs adb
```

The result is saved as `results\<name>\fused.ply`; open it in CloudCompare or MeshLab. The point cloud has no real-world scale. The top of the script has tips on how to film the video.

To render preview images, also run `npm install sharp`, then `node render_preview.mjs results\<name>\fused.ply results\<name>\preview`.

## Not in this repo

These items are listed in `.gitignore` because they are too large for GitHub:

| Item | How to get it |
|---|---|
| `app/node_modules/` | `npm install` |
| `ml/.venv/` | The uv commands above |
| `ml/tools/` (COLMAP, ffmpeg, uv) | Download, as described above |
| `ml/weights/`, `ml/*.pt`, `ml/*.onnx` | Downloaded automatically by `export_pole_model.py` |
| `ml/photogrammetry/inbox/`, `results/` | Your own videos and the files the pipeline produces |
