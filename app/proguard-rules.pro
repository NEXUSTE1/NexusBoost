# Keep JNI bridge methods and classes intact under R8 minification
-keep class com.nexus.androidoptimizer.nexus.NexusNative {
    *;
}
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
