# Keep class and member names intact in published builds so logs, crash reports,
# Binder/AIDL endpoints and OEM framework reflection hooks stay identical to debug.
-dontobfuscate
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*

# Stock AllGo CarPlay entrypoints and Binder/AIDL classes reached by com.allgo.rui and MG4Dash.
-keep class com.allgo.carplay.service.** { *; }
-keep class com.allgo.android.carplay.** { *; }

# MG4Play core classes and coexistence receivers.
-keep class com.mg4play.carplay.** { *; }

# Shared MG4 hardware & contract libraries.
-keep class com.evsuite.hardware.** { *; }
-keep class com.andrerinas.openheadunit.contract.** { *; }
-keepclassmembers class * implements java.lang.reflect.InvocationHandler { *; }

# Pure-JVM protocol dependencies (JmDNS, Concentus). BouncyCastle is called directly without reflection.
-keep class javax.jmdns.** { *; }
-keep class io.github.jaredmdobson.concentus.** { *; }

-dontwarn javax.annotation.**
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
