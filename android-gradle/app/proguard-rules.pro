# ==============================================================================
# Hivebreak (Android ARM64 port of Unvanquished / Daemon Engine)
# R8 / ProGuard Keep Rules
# ==============================================================================

# Keep Hivebreak JNI AdBridge class, RewardCallback, and all members invoked from C++
-keep class com.hivebreak.game.AdBridge {
    *;
}
-keep class com.hivebreak.game.AdBridge$* {
    *;
}

# Keep Start.io (StartApp) SDK classes and members
-keep class com.startapp.** {
    *;
}
-keepattributes Exceptions, InnerClasses, Signature, Deprecated, SourceFile, LineNumberTable, *Annotation*, EnclosingMethod
-dontwarn com.startapp.**

# Keep UnvanquishedActivity & SDL3 JNI entry points invoked from native libmain.so / libSDL3.so
-keep class net.unvanquished.android.UnvanquishedActivity {
    *;
}
-keep class net.unvanquished.android.LauncherActivity {
    *;
}
-keep class org.libsdl.app.** {
    *;
}
