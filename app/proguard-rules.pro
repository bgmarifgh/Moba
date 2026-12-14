# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Shizuku UserService and AIDL keep rules
-keep public class com.example.data.shizuku.ShizukuFileUserService {
    public <init>();
    public <init>(android.content.Context);
    public *;
}
-keep class com.example.data.shizuku.ShizukuSafeFileEngine { *; }
-keep class com.example.data.shizuku.ShizukuSafeFileEngine$* { *; }
-keep class com.example.shizuku.** { *; }
-keep interface * extends android.os.IInterface {
    <methods>;
}
-keep class * extends android.os.Binder {
    public <init>();
    public <init>(android.content.Context);
    *;
}
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Local ADB (libadb-android) & Conscrypt TLS keep rules
-keep class io.github.muntashirakon.adb.** { *; }
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

