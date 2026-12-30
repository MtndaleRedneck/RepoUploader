# Manifest components are kept by the build tools. No reflection or serialization is used by the app.
# OkHttp references optional classes that are absent on Android.
-dontwarn java.beans.**
-keepattributes SourceFile,LineNumberTable
