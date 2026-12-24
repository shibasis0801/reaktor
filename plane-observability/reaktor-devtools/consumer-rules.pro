# Reaktor DevTools consumer R8/ProGuard rules.
# Keeps wire serialization contracts while allowing R8 to tree-shake unreferenced debug handlers.
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class dev.shibasis.reaktor.devtools.**$$serializer { *; }
-keepclassmembers class dev.shibasis.reaktor.devtools.** {
    *** Companion;
}
-keepclasseswithmembers class dev.shibasis.reaktor.devtools.** {
    kotlinx.serialization.KSerializer serializer(...);
}
