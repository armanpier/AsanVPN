# ==========================================
# AsanVPN Release Obfuscation & Security
# ==========================================

# Shrink and optimize bytecode
-allowaccessmodification

# Remove Android debug logging in release builds to prevent leaking connection info
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Keep Native V2Ray (Go JNI runtime) - CRITICAL for VPN tunnel execution
-keep class libv2ray.** { *; }
-keep class go.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Models & Gson cache/telemetry payloads for serialization
-keep class com.asanvpn.app.data.models.** { *; }
-keep class com.asanvpn.app.data.CachedNodeMetric { *; }
-keep class com.asanvpn.app.util.PanelTelemetrySummary { *; }
-keep class com.asanvpn.app.util.DiagnosticReportPayload { *; }
-keep class com.asanvpn.app.util.BroadcastNotificationItem { *; }
-keep class com.asanvpn.app.util.BroadcastNotificationsResponse { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep OkHttp & Okio internals
-dontwarn okhttp3.**
-dontwarn okio.**
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# Keep Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# Keep Android Components referenced in Manifest
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.app.Application
