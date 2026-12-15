// Configuración de compilación del módulo :core:model.
// Contiene exclusivamente los modelos de datos inmutables compartidos entre módulos.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.velocerec.core.model"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        minSdk = 28
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
