# JNI bindings for the bundled libopus call codec.
-keep class app.ezcall.android.NativeCallOpus** { *; }

# Native WebRTC resolves callback classes and methods by their original names.
-keep class org.webrtc.** { *; }
# Preserve JNI bootstrap callbacks. The SDK omits the optional Java class-loader setter's generated helper.
-keep class org.jni_zero.JniZero { private static <methods>; }
-dontwarn org.jni_zero.JniZeroJni
