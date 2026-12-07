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
-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
-renamesourcefileattribute SourceFile

-repackageclasses

# Keep JNI used classes
-keep class com.hinnka.mycamera.raw.DngRawData {
    <init>(...);
    *;
}

# Keep native methods and their classes
-keepclasseswithmembernames class * {
    native <methods>;
}

# --- Ditambahkan oleh audit batch 4 --------------------------------------------------------------

# Gson/Kotlin reflection: R8 mengganti nama field -> JSON preset/pengaturan yang tersimpan tidak
# terbaca lagi (gagal diam-diam, data hilang). WAJIB diverifikasi: grep -rn "Gson\|fromJson" app/src
# lalu tambahkan paket model lain yang diserialisasi lewat refleksi.
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-keepclassmembers class com.hinnka.mycamera.model.** { <fields>; }

# Bugly (flavor default/samsung/meitu/dev) -- aturan resmi dari dokumentasi Bugly.
-dontwarn com.tencent.bugly.**
-keep public class com.tencent.bugly.** { *; }

# JNI callback native -> Java: kelas/method yang di-lookup lewat FindClass/GetMethodID/GetFieldID di
# app/src/main/cpp TIDAK terlihat oleh R8. Kelas yang di-lookup (hasil grep FindClass):
-keep class com.hinnka.mycamera.raw.RawCameraCalibration { <fields>; }
-keep class com.hinnka.mycamera.raw.fotufilm.** { *; }

# Gson serialisasi via refleksi (hasil grep Gson/fromJson): pertahankan field semua model.
-keepclassmembers class com.hinnka.mycamera.camera.** { <fields>; }
-keepclassmembers class com.hinnka.mycamera.data.** { <fields>; }
