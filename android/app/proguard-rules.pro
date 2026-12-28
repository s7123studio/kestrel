# Keep JNI bridge methods called from Rust/Android
-keep class dev.kestrel.linux.bridge.KestrelNativeBridge { *; }
-keep class dev.kestrel.linux.bridge.** { *; }
