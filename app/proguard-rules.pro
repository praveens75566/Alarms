# Keep standard package structure for transparent release binaries & readable crash traces

# Keep AndroidManifest entrypoints
-keep public class com.alarms.sync.AlarmsApplication
-keep public class com.alarms.sync.ui.MainActivity
-keep public class com.alarms.sync.channels.ComposeStubActivity
-keep public class com.alarms.sync.engine.capture.** extends android.app.Service
-keep public class com.alarms.sync.engine.capture.** extends android.app.job.JobService
-keep public class com.alarms.sync.engine.capture.** extends android.content.BroadcastReceiver
-keep public class com.alarms.sync.channels.** extends android.content.BroadcastReceiver
-keep public class com.alarms.sync.channels.** extends android.app.Service

# Keep ViewBinding inflate/bind
-keepclassmembers class com.alarms.sync.databinding.* {
    public static ** inflate(...);
    public static ** bind(...);
}

# OkHttp optional platform / TLS providers not bundled on Android
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.eclipse.jetty.**
-dontwarn okhttp3.internal.platform.**
-dontwarn javax.annotation.**
-dontwarn kotlin.jvm.internal.**

# Strip verbose/debug/info logs in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
