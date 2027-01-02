# SQLCipher ships consumer rules. Tesseract's JNI layer needs its Java members kept.
-keep class com.googlecode.tesseract.android.** { *; }
-keep class com.googlecode.leptonica.android.** { *; }
# Tink references optional compile-time annotations that are not on the runtime classpath.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
# jsoup can use re2j when present; it is not.
-dontwarn com.google.re2j.**
