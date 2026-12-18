# Media3, Compose and AndroidX ship their own consumer rules.
# Widget providers, services and activities are referenced from the manifest and kept automatically.

# yt-dlp wrapper (DAP downloads): reflection-based JSON and process handling.
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**

# Methods the web pages call (YouTube player, DAP screen) must keep their names.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
