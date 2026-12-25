plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// A single long-lived signing identity is supplied by GitHub Actions Secrets.
// The keystore is decoded only into the ignored build directory; never commit it.
val signingSecretNames = listOf(
    "PHONE_MESH_KEYSTORE_BASE64",
    "PHONE_MESH_KEYSTORE_PASSWORD",
    "PHONE_MESH_KEY_ALIAS",
    "PHONE_MESH_KEY_PASSWORD"
)
val signingSecretValues = signingSecretNames.map { providers.environmentVariable(it).orNull }
val hasAnySigningSecret = signingSecretValues.any { !it.isNullOrBlank() }
val hasAllSigningSecrets = signingSecretValues.all { !it.isNullOrBlank() }

if (hasAnySigningSecret && !hasAllSigningSecrets) {
    throw GradleException("PhoneMesh+ signing secrets are incomplete. Configure all four PHONE_MESH_* secrets.")
}

val persistentKeystore = layout.buildDirectory.file("secure-signing/phonemeshplus-release.jks").get().asFile
if (hasAllSigningSecrets) {
    persistentKeystore.parentFile.mkdirs()
    persistentKeystore.writeBytes(java.util.Base64.getDecoder().decode(signingSecretValues[0]!!))
}

android {
    namespace = "org.lweb.phonemeshplus"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.lweb.phonemeshplus"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "2.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (hasAllSigningSecrets) {
        signingConfigs {
            create("persistent") {
                storeFile = persistentKeystore
                storePassword = signingSecretValues[1]
                keyAlias = signingSecretValues[2]
                keyPassword = signingSecretValues[3]
            }
        }
    }

    buildTypes {
        getByName("release") {
            if (hasAllSigningSecrets) {
                signingConfig = signingConfigs.getByName("persistent")
            }
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // The current launcher uses platform Views, not Jetpack Compose.
    // Do not apply the Compose compiler until Compose UI/runtime is added.
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    testImplementation("org.robolectric:robolectric:4.14.1")
    implementation("androidx.core:core-ktx:1.13.1")
}
