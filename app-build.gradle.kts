plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.blitzwr.monitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.blitzwr.monitor"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.3.0-api-prototype"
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
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
