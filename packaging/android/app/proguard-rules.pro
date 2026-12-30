# Called by name from the native code (JNI), so the shrinker must leave them whole.
-keep class org.libsdl.app.** { *; }
-keep class tv.stremioorigin.app.** { *; }
# CloudStream .cs3 plugins load dynamically at runtime via PathClassLoader and expect exact class/method names.
-keep class com.lagradost.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.fleeksoft.ksoup.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class io.ktor.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class kotlinx.serialization.** { *; }
-keep class kotlinx.datetime.** { *; }
-keep class kotlinx.io.** { *; }
-keep class kotlin.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
-dontwarn org.mozilla.javascript.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn java.beans.**
-dontwarn org.jspecify.annotations.**
# Names stay readable in crash reports from logcat.
-dontobfuscate
