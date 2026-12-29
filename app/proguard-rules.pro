# Keep CameraX & Camera2 interop metadata
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# Keep EGL / MediaCodec / ExifInterface callbacks
-keepclassmembers class com.xiaomi15t.dualcam.** {
    native <methods>;
}
