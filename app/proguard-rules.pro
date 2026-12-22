# Keep OpenHand core data models & Android entry points
-keep class com.openhand.agent.core.** { *; }
-keep class com.openhand.agent.android.MainActivity { *; }
-keep class com.openhand.agent.android.OpenHandAccessibilityService { *; }
-keep class com.openhand.agent.android.FloatingHudService { *; }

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
