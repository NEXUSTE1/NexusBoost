# Keep JNI bridge methods and classes intact under R8 minification
-keep class com.nexus.androidoptimizer.nexus.NexusNative {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep Shizuku UserService & AIDL Binder classes intact (instantiated via reflection by Shizuku)
-keep class com.nexus.androidoptimizer.INexusShellService { *; }
-keep class com.nexus.androidoptimizer.INexusShellService$* { *; }
-keep class com.nexus.androidoptimizer.system.NexusShellUserService { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

