-optimizationpasses 5
-allowaccessmodification
-repackageclasses 'o'
-overloadaggressively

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

-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(...);
    public static void checkExpressionValueIsNotNull(...);
    public static void checkNotNullExpressionValue(...);
    public static void checkParameterIsNotNull(...);
    public static void checkNotNullParameter(...);
}

-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
