# Shosta AI prototype: R8/minification is disabled (see app/build.gradle.kts).
# If it is ever enabled, these rules keep the JNI surface intact.

-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep the Kotlin engine facade (JNI looks classes up by name).
-keep class ai.shosta.app.engine.** { *; }