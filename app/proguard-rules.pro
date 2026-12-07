# Keep MRS1 and config models for kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class us.copix.meshrelay.feeder.config.** {
    *** Companion;
}
-keepclasseswithmembers class us.copix.meshrelay.feeder.config.** {
    kotlinx.serialization.KSerializer serializer(...);
}
