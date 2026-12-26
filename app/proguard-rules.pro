# Keep JNI bridge methods and classes intact under R8 minification
-keep class com.nexus.androidoptimizer.nexus.NexusNative {
    *;
}
-keep class com.nexus.androidoptimizer.nexus.Nx3Native {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep Shizuku UserService, DirectShell & AIDL Binder classes intact
-keep class com.nexus.androidoptimizer.INexusShellService { *; }
-keep class com.nexus.androidoptimizer.INexusShellService$* { *; }
-keep class com.nexus.androidoptimizer.system.NexusShellUserService { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.server.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.server.**


