# ProCam v23.0 — Optimized for Samsung Galaxy M17 5G (Exynos 1330)

A high-speed computational camera app for Android 10+ built with CameraX, Camera2 Interop, OpenGL ES 2.0, Jetpack Compose, ONNX Runtime, and LiteRT/TFLite.

## Key Optimizations in v23.0

- **Exynos 1330 (S5E8535) Chipset Optimization**
  - Pinned ONNX Runtime (`QuickSRNet-Small`, `NanoTrack`, `Real-ESRGAN`) and TFLite (`EfficientDet-Lite0`, `PortraitBokeh`) to **2× Cortex-A78** performance cores (eliminating Cortex-A55 straggler stalls).
  - NNAPI FP16 acceleration routed to the **Exynos AI Vision NPU (4.9 TOPS) / Mali-G68 MP2 GPU**.
  - `EncoderSupport` prioritizes Samsung's hardware **Exynos MFC AVC encoder** (`c2.exynos.avc.encoder`) with FHD 30fps / 4K 30fps fallback matching the Galaxy M17 5G sensor.
- **Galaxy M17 50MP f/1.8 OIS Integration**
  - Automatically detects Exynos 1330 / Galaxy M17 5G hardware and prioritizes the **50MP OIS** main camera sensor (`hasOis`, `SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION`).
  - Hardware OIS enabled at session creation across Preview, VideoCapture, and ImageCapture.
- **Insanely Fast Capture + Deferred Full-50MP Post-Processing**
  - Zero-Shutter-Lag (`CAPTURE_MODE_ZERO_SHUTTER_LAG`) enabled by default for instant normal captures.
  - Full 50MP mode uses `CAPTURE_MODE_MINIMIZE_LATENCY` for immediate sensor readout.
  - The shutter unlocks **immediately** after copying raw bytes & closing the hardware `ImageProxy` buffer (<5 ms), while JPEG orientation, bilateral denoise, highlight recovery, sharpening, AI enhancement, and `MediaStore` save run asynchronously in the background.
- **Zero-Crop Horizontal Lock (Same Stabilization)**
  - `HorizonLockMath.compute(..., zeroCrop = true)` sets `safeScale = 1.0f` (100% full FOV, **zero zoom crop**) while preserving the **exact same** 360° counter-rotation, gyro/accel shake compensation, and OIS fusion damping.
  - Updated `HorizonLockGl.kt` OpenGL ES 2.0 shader uses smooth **mirrored-edge reflection fill** with subtle outer fade when rotated/stabilized corners extend outside `[0..1]`, eliminating black corners without cropping.

## Build the APK with GitHub Actions

1. Push the contents of this project to a GitHub repository (branch `main`).
2. Open the **Actions** tab and wait for **Build debug APK** to finish with a green checkmark (or trigger it manually via `workflow_dispatch`).
3. Download the `procam-debug-apk` artifact, unzip it, and install `app-debug.apk`.
