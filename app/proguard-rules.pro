# Preserve readable line numbers in release crash reports
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations
-renamesourcefileattribute SourceFile

# Manifest components & Telecom ConnectionService
-keep class com.localcall.app.LocalCallApp { *; }
-keep class com.localcall.app.MainActivity { *; }
-keep class com.localcall.app.IncomingCallActivity { *; }
-keep class com.localcall.app.service.CallService { *; }
-keep class com.localcall.app.service.BootReceiver { *; }
-keep class com.localcall.app.service.CallActionReceiver { *; }
-keep class com.localcall.app.service.WatchdogWorker { *; }
-keep class com.localcall.app.telecom.LocalCallConnectionService { *; }
-keep class * extends android.telecom.ConnectionService { *; }
-keep class * extends android.telecom.Connection { *; }

# Room database, Entities, DAOs, Converters & KSP generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.localcall.app.data.LocalCallDatabase* { *; }
-keep class com.localcall.app.data.Converters { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-dontwarn androidx.room.paging.**

# Coroutines
-dontwarn kotlinx.coroutines.debug.**

# org.json (framework bootclasspath on Android; JSON dependency on JVM tests)
-dontwarn org.json.**

# Concentus (pure-Java Opus codec)
-keep class io.github.jaredmdobson.concentus.** { *; }
-dontwarn io.github.jaredmdobson.concentus.**
