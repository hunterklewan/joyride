# The WebRTC AAR ships without consumer rules. Its native library looks up
# these callbacks, their declaring classes and their parameter types by name.
-keepclasseswithmembers,includedescriptorclasses class org.webrtc.** {
    @org.webrtc.CalledByNative *;
}
-keepclasseswithmembers,includedescriptorclasses class org.jni_zero.** {
    @org.jni_zero.CalledByNative *;
}


# Shizuku loads the UserService and AIDL stub by class name through reflection from
# the app APK. Keep Shizuku, the provider and our binder classes unobfuscated.
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class inc.fun.joyride.shizuku.** { *; }
-keep class inc.fun.joyride.BuildConfig { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
