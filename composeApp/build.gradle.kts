import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    // iOS se añadirá aquí (iosArm64, iosSimulatorArm64) cuando haya un Mac para compilar.

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.kotlinx.coroutines.play)
            implementation(libs.mlkit.docscanner)
            implementation(libs.mlkit.text)
            implementation(libs.code.scanner)
            implementation(libs.zxing.core)
            implementation(libs.tor.android)
            implementation(libs.jtorctl)
            implementation(libs.androidx.biometric)
            implementation(libs.androidx.fragment)
            implementation(libs.okhttp)
        }
    }
}

android {
    namespace = "net.polis.app"
    buildFeatures { resValues = true }
    compileSdk = 35
    defaultConfig {
        applicationId = "net.polis.app"
        minSdk = 26
        targetSdk = 35
        versionCode = (findProperty("polis.versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("polis.versionName") as String?) ?: "0.1.0"
        // Huella de la web que acompaña a esta versión (la misma cuenta que el flujo de GitHub Pages).
        val webHash = run {
            val md = MessageDigest.getInstance("SHA-256")
            listOf("index.html", "app.js", "crypto.js", "config.js", "vendor.js", "style.css")
                .forEach { f -> rootProject.file("web/$f").takeIf { it.exists() }?.let { md.update(it.readBytes()) } }
            md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }
        resValue("string", "polis_web_hash", webHash)
        // El único puente con el que se vincula un navegador: el mismo que usa la web.
        resValue("string", "polis_puente", Regex("PUENTE = \"(wss://[^\"]+)\"").find(rootProject.file("web/config.js").readText())!!.groupValues[1])
        // Móviles reales (ARM). Reduce el tamaño del APK: Tor y el OCR llevan librerías nativas.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs {
        // Clave de PRUEBAS (pública en el repositorio): solo para compilaciones de desarrollo.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // Clave de PUBLICACIÓN: privada, llega por variables de entorno (secretos de GitHub).
        val ks = System.getenv("POLIS_KEYSTORE_FILE")
        if (!ks.isNullOrBlank()) {
            create("release") {
                storeFile = file(ks)
                storePassword = System.getenv("POLIS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("POLIS_KEY_ALIAS") ?: "polis"
                keyPassword = System.getenv("POLIS_KEY_PASSWORD") ?: System.getenv("POLIS_KEYSTORE_PASSWORD")
            }
        }
    }
    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
    buildTypes {
        getByName("release") {
            // Compilación de publicación: no depurable (no se puede inspeccionar ni extraer datos por USB).
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
