# The release APK's shrinking (build.gradle): code of the libraries that nothing uses is left out.

# A crash report's stack must be readable, and native code and AppCalls find classes by their names.
-dontobfuscate

# The app's own code, whole: libmain.so, libdolphin.so and libbrawlskins.so call it by name, as do AppCalls
# (dolphin-host) and the launcher's page.
-keep class net.brawlonline.** { *; }
-keep class org.libsdl.** { *; }
-keep class org.dolphinemu.** { *; }

# Dolphin's own rules (dolphin/Source/Android/app/proguard-rules.pro, which a library's build doesn't pass on).
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
# Referenced in Dolphin's JNI_OnLoad.
-keep class androidx.core.util.Pair {
    <init>(java.lang.Object, java.lang.Object);
}
