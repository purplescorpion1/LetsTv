# LetsTv ProGuard rules
# Keep ExoPlayer / Media3
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Keep Room entities / DAOs
-keep class com.letstv.app.data.** { *; }

# Keep model classes used by reflection (Hilt / Gson style)
-keep class com.letstv.app.data.model.** { *; }

# Retain Kotlin metadata
-keep class kotlin.** { *; }
-dontwarn kotlin.**
