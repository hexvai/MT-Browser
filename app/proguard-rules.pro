# MT Browser release (R8) rules.

# Keep line numbers for readable crash reports, hide the source file name.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# WebView JavaScript bridge: page JS calls these by name (MediaBridge.NAME),
# so the annotated methods must survive shrinking/obfuscation.
-keepclassmembers class com.mt.browser.MediaBridge {
    @android.webkit.JavascriptInterface public *;
}
-keepclassmembers class com.mt.browser.UserScriptBridge {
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

