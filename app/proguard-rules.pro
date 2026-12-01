# Zaswix Browser ProGuard / R8 Rules

# Keep Mozilla Gecko & GeckoView JNI classes, delegates, and native callbacks
-keep class org.mozilla.gecko.** { *; }
-keep interface org.mozilla.gecko.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-keep interface org.mozilla.geckoview.** { *; }

-dontwarn org.mozilla.gecko.**
-dontwarn org.mozilla.geckoview.**

# Preserve native methods invoked across the Gecko JNI boundary
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Preserve GeckoView Parcelable SessionState classes
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# Preserve Kotlin Coroutines and Jetpack DataStore classes
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# Preserve source line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable
