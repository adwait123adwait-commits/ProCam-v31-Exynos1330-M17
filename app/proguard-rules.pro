# ProCam v24.0 — R8 / ProGuard keep rules

# ONNX Runtime (QuickSRNet-Small, NanoTrack, Real-ESRGAN)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# TensorFlow Lite / LiteRT (EfficientDet-Lite0, Selfie Segmenter)
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# ML Kit Text Recognition
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Firebase Auth, Firebase AI Logic (Gemini Flash / Nano Banana), App Check (Play Integrity)
-keep class com.google.firebase.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn com.google.firebase.**

# AndroidX Credential Manager & Google Identity
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }

# CameraX & Camera2 Interop
-keep class androidx.camera.** { *; }
