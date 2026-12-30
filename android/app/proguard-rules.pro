# NewPipeExtractor (Rhino führt das Player-Skript von YouTube aus)
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn com.google.re2j.**
-dontwarn jdk.dynalink.**

# Fehlerberichte sollen lesbar sein (der Quelltext ist ohnehin öffentlich)
-keepnames class app.wavely.android.**
-keepnames class * extends java.lang.Throwable
-keepattributes SourceFile,LineNumberTable
