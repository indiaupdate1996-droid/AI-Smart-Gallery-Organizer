plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.aismartgallery.organizer"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.aismartgallery.organizer"
        minSdk = 29
        targetSdk = 35
        versionCode = 5
        versionName = "1.4-gallery-fix"
        buildConfigField("String", "AI_BACKEND_URL", "\"https://YOUR-SERVER.example.com/analyze\"")
        buildConfigField("String", "AI_BACKEND_TOKEN", "\"REPLACE_WITH_APP_ACCESS_TOKEN\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    // Bundled ML Kit model: image labeling works offline after installation.
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("com.google.android.gms:play-services-tasks:18.2.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
}
