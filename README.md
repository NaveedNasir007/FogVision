# FogVision

Android app that uses the back camera and removes fog/haze from the live view.

## How it works

- **Dark Channel Prior dehazing** (He et al., 2009) estimates how much haze
  each pixel carries, then removes it using the atmospheric light colour.
- A **guided filter** (He et al., 2010) refines the haze map so edges stay sharp.
- An optional **contrast stretch** with temporal smoothing restores the
  tonal range that fog flattens, without flicker.
- Everything runs on the phone, on each camera frame. No network access.

Files:

| File | Purpose |
|---|---|
| `app/src/main/java/com/example/fogvision/DehazeProcessor.java` | Fog-removal engine (pure Java, no Android APIs) |
| `app/src/main/java/com/example/fogvision/MainActivity.java` | CameraX capture, display, toggle, strength slider |
| `tools/DehazeTest.java` | Synthetic-fog test that runs on a desktop JVM |

## Build the APK

### Option A: Android Studio (recommended)

1. Install Android Studio (Ladybug or newer). It includes the SDK and JDK 17.
2. `File > Open` and select this `FogVision` folder. Let Gradle sync.
3. `Build > Build Bundle(s) / APK(s) > Build APK(s)`.
4. The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

Install it on a phone with *Settings > Apps > Install unknown apps* enabled, or with `adb install app/build/outputs/apk/debug/app-debug.apk`.

### Option B: GitHub Actions (no local tools)

Push this folder to a GitHub repository. The workflow in `.github/workflows/build-apk.yml`
builds `app-debug.apk` and attaches it as the run's artifact (*Actions > Build debug APK > Artifacts*).

### Option C: command line

Needs JDK 17, Android SDK (platform 34, build-tools 34.0.0) and `ANDROID_HOME` set:

```
gradle wrapper --gradle-version 8.9   # once, generates ./gradlew
./gradlew :app:assembleDebug
```

## Using the app

- Point the camera at the foggy scene. The view shows the dehazed image.
- **Fog removal** switch: compare the raw camera view with the processed view.
- **Strength** slider: 0.50 (gentle) to 1.00 (strongest). Strong settings can
  make distant fog look darker and noisier, so tune it per scene.
- The top-left label shows whether fog removal is on and the processing rate.

## Verify the algorithm on a desktop

```
javac -d out app/src/main/java/com/example/fogvision/DehazeProcessor.java tools/DehazeTest.java
java -cp out DehazeTest
```

The test renders a known clear scene under synthetic fog and checks that the
output is closer to the clear image and has more contrast than the foggy input.

## Known limits

- Dehazing is a physical approximation. It works best on scenes with some
  depth variation. Very uniform white fog has little contrast to recover.
- The processing rate depends on the phone. The analysis size is 480x360.
  Lower `TARGET_W`/`TARGET_H` in `MainActivity` for more frames per second.
- The app has not been run on a physical phone yet. Test it on a device.
