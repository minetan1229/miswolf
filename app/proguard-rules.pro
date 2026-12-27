# miswolf R8 / ProGuard keep rules

# Keep JNI entry points and native methods in NativeBridge
-keep class com.miswolf.app.nativebridge.NativeBridge {
    *;
}
-keepclassmembers class com.miswolf.app.nativebridge.NativeBridge {
    native <methods>;
}

# Keep classes/members explicitly annotated with @androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Keep ONNX Runtime JNI classes
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep kotlinx.serialization generated serializers & DTOs
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.miswolf.domain.contracts.**$$serializer { *; }
-keepclassmembers class com.miswolf.domain.contracts.** {
    *** Companion;
}
-keep,includedescriptorclasses class com.miswolf.app.ui.navigation.**$$serializer { *; }
-keepclassmembers class com.miswolf.app.ui.navigation.** {
    *** Companion;
}
