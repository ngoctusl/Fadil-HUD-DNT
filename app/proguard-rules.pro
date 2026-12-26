-keepattributes *Annotation*
-keep class com.fadil.obdhud.data.** { *; }
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
-dontwarn org.apache.commons.compress.**
-dontwarn java.nio.file.**

# OkHttp3 (Gemini Live WebSocket)
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
