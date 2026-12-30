# NewPipeExtractor (Rhino führt das Player-Skript von YouTube aus)
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.tools.**
-dontwarn java.beans.**
-dontwarn javax.script.**
-dontwarn com.google.re2j.**
-dontwarn jdk.dynalink.**
