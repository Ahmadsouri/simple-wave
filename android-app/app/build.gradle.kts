plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val updateManifestUrl = providers.gradleProperty("simpleWaveUpdateManifestUrl")
    .orElse(providers.environmentVariable("SIMPLE_WAVE_UPDATE_MANIFEST_URL"))
    .getOrElse("")
val releaseKeystorePath = providers.environmentVariable("SIMPLE_WAVE_ANDROID_KEYSTORE_PATH").orNull
val releaseKeystorePassword = providers.environmentVariable("SIMPLE_WAVE_ANDROID_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("SIMPLE_WAVE_ANDROID_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("SIMPLE_WAVE_ANDROID_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

android {
    namespace = "com.streamapp.receiver"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.streamapp.receiver"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"${updateManifestUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        )
    }

    if (hasReleaseSigning) {
        signingConfigs.create("release") {
            storeFile = file(releaseKeystorePath!!)
            storePassword = releaseKeystorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        getByName("release") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.plasmoverse:concentus:1.0.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
