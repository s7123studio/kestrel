# Keep JNI bridge methods called from Rust/Android
-keep class dev.kestrel.linux.bridge.KestrelNativeBridge { *; }
-keep class dev.kestrel.linux.bridge.** { *; }
-keep class dev.kestrel.linux.system.** { *; }
-keep class dev.kestrel.linux.adb.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn java.lang.invoke.**
-dontwarn org.bouncycastle.**
