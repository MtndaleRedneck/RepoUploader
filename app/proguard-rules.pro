# Manifest components are kept by the build tools. No reflection or serialization is used by the app.
# snakeyaml-engine (workflow input parsing) and OkHttp reference optional classes that are absent on Android.
-dontwarn org.snakeyaml.engine.**
-dontwarn java.beans.**
-keepattributes SourceFile,LineNumberTable
