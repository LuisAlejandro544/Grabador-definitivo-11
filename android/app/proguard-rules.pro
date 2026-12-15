# Reglas ProGuard para preservar métodos JNI llamados desde Rust (`velocerec_core`).
-keep class com.velocerec.core.rustbridge.** { *; }
-keepclassmembers class com.velocerec.core.rustbridge.** { *; }
