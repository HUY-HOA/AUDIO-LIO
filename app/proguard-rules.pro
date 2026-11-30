# Preserve stack trace line numbers while removing the original source filename.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep runtime annotations and generic signatures used by Android/library APIs.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Avoid broad package-wide keep rules. Android manifest components are retained
# by the Android Gradle Plugin, and WebRTC/OkHttp/Firebase ship consumer rules.
