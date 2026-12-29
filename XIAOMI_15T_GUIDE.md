# DualCam 15T — Build, Sideload & Test Guide (Xiaomi 15T / HyperOS 3)

This guide covers building, sideloading, and verifying **DualCam 15T** (`com.xiaomi15t.dualcam`) on a **Xiaomi 15T** running **Android 16 / Xiaomi HyperOS 3** (MediaTek Dimensity 8400 Ultra).

---

## 1. Device Hardware Alignment (Xiaomi 15T)

| Sensor / Subsystem | Xiaomi 15T Spec | App Handling |
| --- | --- | --- |
| Rear Main (`1x`) | 50 MP, 23 mm eq., f/1.62 | Default rear lens in Dual & Single modes |
| Rear Ultrawide (`0.6x`) | 12 MP, 15 mm eq., f/2.2 | Exposed via `0.6x 15mm` pill when logical camera zoom range supports `< 0.72x` |
| Rear Telephoto (`2x`) | 50 MP, 46 mm eq., f/1.9 | Exposed via `2x 46mm` pill when zoom range supports `>= 2.0x` |
| Front Camera | 32 MP, 21 mm eq., f/2.2 | Concurrent partner + Forced Landscape 16:9 Lock |
| Display | 6.83" AMOLED (1280×2772) | Edge-to-edge OLED black HUD with frosted pills & Leica red/amber accents |
| SoC | Dimensity 8400 Ultra | GPU compositing via OpenGL ES 2.0 OES textures + HW `MediaCodec` (`video/avc`) |
| OS | Android 16 / HyperOS 3 | `minSdk = 28`, `targetSdk = 36`, Scoped Storage (`DCIM/DualCam/`) |

---

## 2. Project Architecture

```text
app/src/main/java/com/xiaomi15t/dualcam/
├── MainActivity.kt                      # Permissions, edge-to-edge OLED chrome, orientation listener
├── model/
│   └── CameraModels.kt                  # StateFlow models, PipTransform, LensPreset, DualLayoutMode
├── camera/
│   ├── CameraCapabilityChecker.kt       # CameraX & Camera2 concurrentCameraIds probe + focal detection
│   ├── DualCameraManager.kt             # CameraX ConcurrentCamera -> Camera2 fallback -> Single fallback
│   ├── Camera2DualEngine.kt             # Graceful Camera2 SessionConfiguration concurrent fallback
│   ├── LandscapeCropProcessor.kt        # Forced Landscape 16:9 math, face bias, EXIF/MP4 metadata
│   ├── GlDualCompositor.kt              # Dual OES OpenGL ES 2.0 compositor (SDF rounded PiP + Split + Snapshot)
│   └── EglCore.kt                       # EGL14 window/pbuffer/MediaCodec surface helper
├── media/
│   ├── PhotoStitcher.kt                 # Rear+Front PiP/Split JPEG/PNG stitcher + ExifInterface writer
│   ├── VideoCompositorRecorder.kt       # MediaCodec H.264 + AudioRecord AAC + MediaMuxer MP4 recorder
│   └── MediaStoreSaver.kt               # Scoped Storage DCIM/DualCam/ saver (IS_PENDING safe)
└── ui/
    ├── theme/Theme.kt                   # Xiaomi / Leica OLED dark color palette
    ├── CameraViewModel.kt               # Unidirectional StateFlow controller & lifecycle cleanup
    ├── CameraScreen.kt                  # Viewfinder, gestures (pinch zoom, tap focus), HUD
    ├── PermissionScreen.kt              # CAMERA & RECORD_AUDIO rationale flow
    └── components/
        ├── TopControlBar.kt             # Flash, Aspect Ratio, PiP/Split, 16:9 Lock, JPG/PNG, Mic
        ├── BottomControlBar.kt          # 0.6x/1x/2x pills, PHOTO/VIDEO/DUAL mode pill, Leica shutter
        ├── PipOverlayChrome.kt          # Draggable & corner-resizable PiP chrome synced 1:1 with GL shader
        ├── FocusExposureOverlay.kt      # Tap-to-focus reticle + EV exposure slider
        └── CapabilityBanner.kt          # In-app fallback/resolution warning banner
```

---

## 3. Building the APK

### Option A — Android Studio
1. Open the `XiaomiDualCam/` folder in **Android Studio** (JDK 17+ bundled).
2. Let Gradle sync (uses AGP `8.10.1`, Kotlin `2.1.21`, CameraX `1.5.3`, Compose BOM `2025.08.00`).
3. Ensure **Android SDK Platform 36** and **Build-Tools 35.0.0** are installed via SDK Manager.
4. Select **Build → Build Bundle(s) / APK(s) → Build APK(s)** (or Run directly to the Xiaomi 15T).

### Option B — Command Line (`gradlew`)
```bash
# Run JVM unit tests (Forced 16:9 math, EXIF mapping, PiP/Split bounds)
./gradlew testDebugUnitTest

# Build Debug APK
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk

# Build minified Release APK (configure signingConfig first for Play/production)
./gradlew assembleRelease
```

---

## 4. Preparing & Sideloading on Xiaomi 15T (HyperOS 3)

HyperOS 3 requires **two** developer switches to allow `adb install`:

1. Open **Settings → About phone** and tap **OS version** 7 times to unlock Developer Options.
2. Open **Settings → Additional settings → Developer options**:
   - Enable **USB debugging**.
   - Enable **Install via USB** (requires Mi Account & SIM verification once).
   - *(Optional, if testing long recordings)* Disable **Pause app activity if unused** under App Info.
3. Connect Xiaomi 15T via USB-C and verify ADB detection:
   ```bash
   adb devices
   ```
4. Install and launch the debug build:
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb shell am start -n com.xiaomi15t.dualcam.debug/com.xiaomi15t.dualcam.MainActivity
   ```
5. When prompted on first launch, grant **Camera** and **Microphone** permissions ("While using the app").

### HyperOS 3 Battery & Thermal Tip
For uninterrupted long reaction videos:
- **App Info → Battery saver → No restrictions** (prevents HyperOS from throttling background audio encoding when screen brightness dims).
- The app automatically caps concurrent dual streams to **1080p 30fps** (or **720p 30fps** if the vendor HAL rejects 1080p concurrent pairing) to minimize Dimensity 8400 Ultra thermal buildup.

---

## 5. On-Device Verification Checklist

### A. Startup Concurrent Capability Check
- On first open in `DUAL` mode, confirm both Rear and Front live feeds render simultaneously.
- Check logcat for the active backend and chosen stream resolution:
  ```bash
  adb logcat -s CameraCapChecker DualCameraManager Camera2DualEngine GlDualCompositor VideoCompositorRecorder
  ```
- If Xiaomi's HyperOS 3 HAL rejects CameraX `ConcurrentCamera` with `ImageCapture`, verify the app automatically shows the info banner and switches to **GPU instant stitch** (or **Camera2 `SessionConfiguration` fallback**).

### B. Dual Camera Mode (Photo & Video)
1. **PiP Layout**:
   - Drag the rounded-corner Front overlay across corners while previewing **and** while actively recording video — confirm smooth movement with zero stutter and burned-in rounded corners in the saved MP4.
   - Drag the bottom-right corner handle to resize the PiP window live.
   - Double-tap the PiP (or tap the swap icon) to swap Front ↔ Rear live.
2. **Split Screen (50/50)**:
   - Toggle `PiP` → `Split` in the top bar.
   - Hold the phone in **Portrait**: confirm Top/Bottom 50/50 split.
   - Rotate the phone sideways (**Landscape**): confirm automatic switch to Left/Right 50/50 split.
3. **Dual Photo Capture**:
   - Switch the chip above the shutter to `Photo`.
   - Test both `JPG` and `PNG` format pills and verify stitched files appear in **Gallery → Albums → DualCam** (`DCIM/DualCam/DUALCAM_DUAL_*.jpg/.png`).
4. **Dual Video Recording**:
   - Switch the chip above the shutter to `Video`.
   - Record a 10–15 second clip speaking near the mic.
   - Verify the saved `DCIM/DualCam/DUALCAM_VID_*.mp4` has synchronized audio/video and plays upright in Xiaomi Gallery & Google Photos.

### C. Forced Landscape Front Camera (16:9 Lock) in Portrait
1. Hold the Xiaomi 15T **vertically in Portrait**.
2. Confirm **`16:9 Lock`** in the top bar is highlighted **amber**:
   - **In Single Front Mode (`PHOTO` / `VIDEO` → flip to Front):**
     - Preview frames a crisp horizontal **16:9 landscape** region centered slightly upward around your face/shoulders (no stretching!).
     - Saved **photo** opens upright as a true landscape `16:9` image (verify with `exiftool` or Gallery → Details: `ORIENTATION_NORMAL`, `width > height`).
     - Saved **video** encodes as true landscape `1920×1080` (or `1280×720`) with `orientationHint = 0`.
   - **In Dual Camera Mode (`PiP` / `Split`):**
     - Front PiP window automatically adopts a wide `16:9` rounded box with a subtle `16:9` badge.
     - Turning **`16:9 Lock` OFF** restores standard portrait framing in the front feed immediately.

### D. Optics, Focus & Lifecycle
- Test pinch-to-zoom and `0.6x` / `1x` / `2x` pills (if the logical concurrent camera ID restricts `0.6x`, the app hides the unsupported pill and surfaces a warning banner automatically).
- Tap anywhere on the viewfinder to confirm focus reticle + EV slider update exposure smoothly.
- Press Home / lock screen during active recording → confirm the MP4 finalizes cleanly in `DCIM/DualCam/`, camera LED turns off immediately, and resuming the app restores the preview without leaks or black screen.

---

## 6. Known Vendor HAL Caveats & Troubleshooting

| Symptom | Likely Cause on HyperOS 3 / Dimensity | Fix / Built-in Handling |
| --- | --- | --- |
| `0.6x` pill hidden in Dual mode | Xiaomi restricts concurrent Camera2 logical ID to main+telephoto (`1x–2x`) | Expected HAL limit; switch to single `PHOTO`/`VIDEO` mode for full 15mm ultrawide |
| `1080p` concurrent fails to bind | Concurrent ISP bandwidth limit on specific HyperOS firmware build | App automatically falls back to `720p 30fps` and shows an amber warning banner |
| Camera2 fallback banner shown | CameraX concurrent binding rejected by HAL | `Camera2DualEngine` opens both sensors directly via `SessionConfiguration` |
| Slight audio silence | Microphone permission declined or held by VoIP app | Tap the Mic icon in the top bar / grant `RECORD_AUDIO` in App Info |
| App refuses to install (`INSTALL_FAILED_USER_RESTRICTED`) | **Install via USB** disabled in HyperOS Developer Options | Enable **Install via USB** + confirm prompt on screen |
