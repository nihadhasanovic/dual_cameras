# The native half of graphics-core looks these up when it loads. The library's own rules keep them
# only while its class EGLExt is there, which R8 folds into its callers.
-keep @androidx.graphics.utils.JniVisible class *
-keepclassmembers class * {
    @androidx.graphics.utils.JniVisible *;
}
