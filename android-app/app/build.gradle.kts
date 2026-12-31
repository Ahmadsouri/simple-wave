plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val updateManifestUrl = providers.gradleProperty("simpleWaveUpdateManifestUrl")
    .orElse(providers.environmentVariable("SIMPLE_WAVE_UPDATE_MANIFEST_URL"))
    .getOrElse("")

android {
    namespace = "com.streamapp.receiver"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.streamapp.receiver"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"${updateManifestUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        )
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
