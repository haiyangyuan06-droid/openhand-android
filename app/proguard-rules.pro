# Keep Android manifest entry points only; allow R8 to shrink and obfuscate core engine classes
-keep class com.openhand.agent.android.MainActivity { *; }
-keep class com.openhand.agent.android.OpenHandAccessibilityService { *; }
-keep class com.openhand.agent.android.FloatingHudService { *; }

# Keep enum valueOf/values used by persisted config & JSON action parsing
-keepclassmembers enum com.openhand.agent.core.VisionMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum com.openhand.agent.core.SafetyCategory {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Google Tink / Jetpack Security EncryptedSharedPreferences
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn com.google.errorprone.annotations.**
