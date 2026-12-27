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

# kotlinx.serialization (compile-time JSON DTOs)
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.fadil.obdhud.**$$serializer { *; }
-keepclassmembers class com.fadil.obdhud.** {
    *** Companion;
}
-keepclasseswithmembers class com.fadil.obdhud.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# mik3y/usb-serial-for-android (FTDI, CH340, CP2102, PL2303, CDC)
-keep class com.hoho.android.usbserial.** { *; }
-dontwarn com.hoho.android.usbserial.**
