# ------------------------------------------------------------------
# JNI: libwa_bridge.so resolve estes nomes por símbolo
# (Java_com_marinov_wastickeraudiocreator_...). Renomear = UnsatisfiedLinkError.
# ------------------------------------------------------------------
-keep class com.marinov.wastickeraudiocreator.whatsapp.WhatsAppBridge { *; }
-keep class com.marinov.wastickeraudiocreator.stickers.AnimatedWebp { *; }
-keep class com.marinov.wastickeraudiocreator.stickers.MediaEncoder { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ------------------------------------------------------------------
# androidx.startup / lifecycle: inicializadores são instanciados por nome
# a partir do InitializationProvider.
# ------------------------------------------------------------------
-keep class androidx.startup.** { *; }
-keep class * implements androidx.startup.Initializer { *; }
-keep class androidx.lifecycle.** { *; }

# ------------------------------------------------------------------
# Kotlin: não deixar o R8 estreitar acesso / fundir a hierarquia de
# coleções (origem do IllegalAccessError no release).
# ------------------------------------------------------------------
-keep class kotlin.collections.** { *; }
-keep class kotlin.jvm.internal.** { *; }
-keepclassmembers class kotlin.Metadata { *; }

# ------------------------------------------------------------------
# Coroutines
# ------------------------------------------------------------------
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlinx.coroutines.**

# ------------------------------------------------------------------
# Geral
# ------------------------------------------------------------------
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-dontwarn org.jetbrains.annotations.**