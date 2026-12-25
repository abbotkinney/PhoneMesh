plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.lweb.phonemeshplus"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.lweb.phonemeshplus"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-rp13-adapter"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    implementation("androidx.core:core-ktx:1.13.1")
}
