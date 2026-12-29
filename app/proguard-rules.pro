# MT Browser release (R8) rules.

# Keep line numbers for readable crash reports, hide the source file name.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# WebView JavaScript bridge: page JS calls these by name (MediaBridge.NAME),
# so the annotated methods must survive shrinking/obfuscation.
-keepclassmembers class com.mt.browser.MediaBridge {
    @android.webkit.JavascriptInterface public *;
}
-keepattributes JavascriptInterface

# Media3 / ExoPlayer: keep the public API surface the app + renderers use;
# the library ships its own consumer rules for the rest.
-dontwarn androidx.media3.**
-keep class androidx.media3.** { *; }
-keep interface androidx.media3.** { *; }

# OkHttp / Okio optional-platform references.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepattributes Signature
-keepattributes *Annotation*

# yt-dlp (youtubedl-android): no consumer rules ship in the AARs. The mapper
# classes are filled by Jackson reflection from yt-dlp JSON, and the library
# entry points are called from Java, so keep them whole.
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.youtubedl_common.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
# Jackson databind (VideoInfo mapping) + Kotlin stdlib used by the library.
-keep class com.fasterxml.jackson.** { *; }
-keep interface com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-keep class kotlin.** { *; }
-keep interface kotlin.** { *; }
-dontwarn kotlin.**
# commons-compress is used reflectively (archive factories / service
# loading) during yt-dlp payload extraction; R8 stripping/obfuscating it
# crashed "Get video" on first use. Keep it whole.
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn org.apache.commons.io.**
