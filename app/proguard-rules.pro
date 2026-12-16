# Freefall Android R8 / ProGuard rules

# Preserve generic signatures, annotations, and line numbers for diagnostics and serialization
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# --- Android Application, Activity, and Service Entrypoints ---
-keep class ai.freefall.android.FreefallApp { *; }
-keep class ai.freefall.android.ui.MainActivity { *; }
-keep class ai.freefall.android.capture.ScreenCaptureService { *; }
-keep class ai.freefall.android.control.FreefallAccessibilityService { *; }

# --- kotlinx.serialization (1.7.3) ---
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class ai.freefall.android.**$$serializer { *; }
-keepclassmembers class ai.freefall.android.** {
    *** Companion;
}
-keepclasseswithmembers class ai.freefall.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keep class <1>$$serializer { *; }

# --- OkHttp 4.12.0, OkHttp-SSE & Okio ---
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class okhttp3.sse.** { *; }
-keep interface okhttp3.sse.** { *; }
-keep class okio.** { *; }

-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# --- androidx.security:security-crypto & Tink ---
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite { <fields>; }
-keep class com.google.crypto.tink.proto.** { *; }
