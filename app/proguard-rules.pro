# Tencent Cloud SOE SDK and its OkHttp/Gson dependencies are reflective.
-keep class com.tencent.cloud.soe.** { *; }
-keep class com.google.gson.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn com.google.gson.**
