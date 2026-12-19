# Keep FFmpegKit and WebView JS bridge classes
-keep class com.arthenica.ffmpegkit.** { *; }
-keep class com.arthenica.smartexception.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
