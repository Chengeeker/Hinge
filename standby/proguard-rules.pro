# These classes are loaded by the framework in the Hinge process. Keep their
# entry points and keep UI-only optimizations separate from the hook path.
-keep class com.hinge.standby.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod
-dontwarn io.github.libxposed.annotation.**
-dontwarn io.github.libxposed.api.**
