# miswolf R8 / ProGuard keep rules

# Keep line numbers, source filenames & generic metadata for readable stack traces and kotlinx.serialization
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*

# Keep JNI entry points and native methods in NativeBridge
-keep class com.miswolf.app.nativebridge.NativeBridge {
    *;
}

# Keep classes/members explicitly annotated with @androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Keep ONNX Runtime JNI classes
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep kotlinx.serialization generated serializers, custom serializers, data objects, enums & DTOs
-dontnote kotlinx.serialization.AnnotationsKt
-keep class com.miswolf.domain.contracts.ParamValueSerializer { *; }

-keep,includedescriptorclasses class com.miswolf.domain.contracts.**$$serializer { *; }
-keepclassmembers class com.miswolf.domain.contracts.** {
    *** Companion;
    public static ** INSTANCE;
    public static **[] values();
    public static ** valueOf(java.lang.String);
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.miswolf.domain.contracts.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.miswolf.app.ui.navigation.**$$serializer { *; }
-keepclassmembers class com.miswolf.app.ui.navigation.** {
    *** Companion;
    public static ** INSTANCE;
    public static **[] values();
    public static ** valueOf(java.lang.String);
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.miswolf.app.ui.navigation.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep,includedescriptorclasses class com.miswolf.app.update.**$$serializer { *; }
-keepclassmembers class com.miswolf.app.update.** {
    *** Companion;
    public static ** INSTANCE;
    public static **[] values();
    public static ** valueOf(java.lang.String);
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class com.miswolf.app.update.** {
    kotlinx.serialization.KSerializer serializer(...);
}
