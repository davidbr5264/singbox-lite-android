-keep class io.nekohasekai.libbox.** { *; }
-keep class * implements io.nekohasekai.libbox.** { *; }
-keepclassmembers class * implements io.nekohasekai.libbox.** { *; }
-dontwarn io.nekohasekai.libbox.**
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class com.example.singboxlite.**$$serializer { *; }
-keepclassmembers class com.example.singboxlite.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.singboxlite.** {
    kotlinx.serialization.KSerializer serializer(...);
}
