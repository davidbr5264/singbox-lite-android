-keep class io.nekohasekai.libbox.**$* { *; }
-keep class * implements io.nekohasekai.libbox.PlatformInterface { *; }
-keep class * implements io.nekohasekai.libbox.CommandServerHandler { *; }
-keep class * implements io.nekohasekai.libbox.LocalDNSTransport { *; }
-keep class * implements io.nekohasekai.libbox.NetworkInterfaceIterator { *; }
-keep class * implements io.nekohasekai.libbox.StringIterator { *; }
-keepclassmembers class io.nekohasekai.libbox.** {
    public *;
}
-dontwarn io.nekohasekai.libbox.**
