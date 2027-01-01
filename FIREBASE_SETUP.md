# Firebase & Google Sign-In Setup (Gemini Cloud AI)

No API keys are hardcoded in ProCam. To enable **Google Sign-In** and **Gemini Flash / Nano Banana** cloud photo enhancement:

1. Open the [Firebase Console](https://console.firebase.google.com/) and create or select a project.
2. Add an Android app with package name **`com.example.procam`**.
3. Register the **SHA-1** and **SHA-256** fingerprints of `keystore/debug.keystore` (password: `android`, alias: `androiddebugkey`):
   ```bash
   keytool -list -v -keystore keystore/debug.keystore -alias androiddebugkey -storepass android -keypass android
   ```
4. Download `google-services.json` and place it at `app/google-services.json`.
5. Enable **Authentication → Sign-in method → Google**.
6. Enable **App Check → Play Integrity** (register the debug token from **Settings → Copy App Check token** for debug builds).
7. Enable **Firebase AI Logic (Gemini API)**.
8. Push to GitHub — Gradle applies `com.google.gms.google-services` automatically when `app/google-services.json` exists.

When offline or signed out, ProCam automatically falls back to its **Exynos 1330 on-device AI** pipeline.
