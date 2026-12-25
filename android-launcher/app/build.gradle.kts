plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "org.lweb.phonemeshplus"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.lweb.phonemeshplus"
        minSdk = 29
        targetSdk = 35
        versionCode = 5
        versionName = "2.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildTypes { getByName("release") { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

chaquopy {
    defaultConfig { version = "3.11" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.21")
    testImplementation("org.robolectric:robolectric:4.14.1")
    implementation("androidx.core:core-ktx:1.13.1")
}

val syncPinnedRp13Python = tasks.register<Copy>("syncPinnedRp13Python") {
    val rp13Root = rootProject.projectDir.parentFile.resolve("RP13")
    from(rp13Root) { include("*.py") }
    into(layout.projectDirectory.dir("src/main/python"))
}
tasks.configureEach {
    if (name.endsWith("PythonSources")) dependsOn(syncPinnedRp13Python)
}
