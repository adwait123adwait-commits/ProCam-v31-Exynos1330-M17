# ProCam architecture

```mermaid
flowchart LR
  UI[Compose UI] --> Engine[CameraEngine / CameraX]
  Engine --> Proc[HDR, night, colour]
  Proc --> Store[MediaStore atomic write]
  Proc --> Queue[EnhanceService job files] --> SR[Real-ESRGAN, ONNX] --> Store
  UI --> Auth[CloudAuth: Google sign-in] --> Gemini[Firebase AI Logic]
  UI --> Aids[LiveAids: peaking, histogram]
```

## Folders
- `app/src/main/java/com/example/procam/` Kotlin sources
- `app/src/main/assets/` models
- `keystore/` fixed debug key
- `app/google-services.json.template` shape only; download the real file from Firebase

## Firebase setup
1. Add an Android app, package `com.example.procam`.
2. SHA-1 `46:EA:94:C6:8D:4E:A4:67:5A:36:03:D1:48:0B:03:EE:B4:5B:EF:E4`
3. SHA-256 `52:61:90:71:B5:6D:52:4D:38:56:3B:66:4E:45:D8:A0:E9:C1:FC:F8:B0:97:E3:46:E1:FB:A4:89:2C:30:03:86`
4. Enable Google sign-in and AI Logic; put `google-services.json` in `app/`.
5. Debug builds: register the App Check debug token. Release builds use Play Integrity.

## Test checklist
- Portrait and landscape shots save the right way up.
- Peak and Hist update while framing.
- Enhancement finishes with the screen off and resumes after the app is killed.
- Airplane mode: cloud edit falls back to on-phone processing.
- Time shutter lag, shot-to-shot and enhance time; watch RAM and heat.

## Not built yet
RAW/DNG multi-frame pipeline, Vulkan/NDK, LiteRT, Room training with WorkManager, segmentation,
zero-crop stabilisation, Best Shot, Display P3, scene detection, Gemini critique/captions,
libs.versions.toml, R8 rules (minification is off).
