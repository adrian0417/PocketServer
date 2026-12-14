plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firma release: keystore EXTERNO al repo, nunca versionado.
// Se lee de variables de entorno (CI/local) o de propiedades Gradle
// en ~/.gradle/gradle.properties (fuera del repo). Sin ellas, el
// release se genera sin firmar (APK/AAB no instalables/publicables).
// Ver docs/publicacion.md y app/keystore.properties.example.
val releaseKeystore: String? =
    System.getenv("NESTSTORE_KEYSTORE")
        ?: System.getenv("REDMI_DRIVE_KEYSTORE")
        ?: providers.gradleProperty("redmiDriveKeystore").orNull
val releaseStorePassword: String? =
    System.getenv("NESTSTORE_KEYSTORE_PASSWORD")
        ?: System.getenv("REDMI_DRIVE_KEYSTORE_PASSWORD")
        ?: providers.gradleProperty("redmiDriveKeystorePassword").orNull
val releaseKeyAlias: String? =
    System.getenv("NESTSTORE_KEY_ALIAS")
        ?: System.getenv("REDMI_DRIVE_KEY_ALIAS")
        ?: providers.gradleProperty("redmiDriveKeyAlias").orNull
val releaseKeyPassword: String? =
    System.getenv("NESTSTORE_KEY_PASSWORD")
        ?: System.getenv("REDMI_DRIVE_KEY_PASSWORD")
        ?: providers.gradleProperty("redmiDriveKeyPassword").orNull
val hasReleaseSigning = listOf(
    releaseKeystore, releaseStorePassword, releaseKeyAlias, releaseKeyPassword
).all { !it.isNullOrBlank() }


android {
    namespace = "es.redmidrive.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "es.redmidrive.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 69
        versionName = "1.50.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Análisis local opt-in (v1.25.0, C1): ML Kit on-device con
    // modelo empaquetado (sin descarga ni nube). OCR latino +
    // etiquetado de objetos/escenas; apagado por defecto en Ajustes.
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    // Escáner QR de unión de nodos (v1.42.0): ZXing core, decodifica
    // en local desde la luminancia Y de Camera2, sin nube.
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
