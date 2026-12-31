import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Firebase says when the shared list was changed elsewhere. Its file is git-ignored; without it the
// app works, and only looks for changes while it is open.
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

val secrets = Properties().apply {
    val f = rootProject.file("secrets.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun secret(name: String) = secrets.getProperty(name)?.trim().orEmpty()

android {
    namespace = "com.eddigits.eddido"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        // Not the package of 2.x, whose signing key is lost: this one installs beside it.
        applicationId = "com.edwin.eddido"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "3.0.0"
    }

    signingConfigs {
        create("release") {
            val store = secret("RELEASE_STORE_FILE")
            if (store.isNotEmpty()) {
                storeFile = rootProject.file(store)
                storePassword = secret("RELEASE_STORE_PASSWORD")
                keyAlias = secret("RELEASE_KEY_ALIAS")
                keyPassword = secret("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without a key of its own, the one that this machine signs all the owner's apps with.
            signingConfig = signingConfigs.getByName(if (secret("RELEASE_STORE_FILE").isNotEmpty()) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        // Compose keeps its drawing queue for as long as the process lives, so what one class of tests
        // leaves in it would stop the drawing of the next.
        unitTests.all { it.forkEvery = 1 }
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Tells the app that the shared list was changed elsewhere.
    implementation("com.google.firebase:firebase-messaging:24.1.2")
    // Not used here, but Firebase brings one so old that asking for a permission wouldn't work with it.
    implementation("androidx.fragment:fragment:1.8.9")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM tests (Android's copy is only stubs there).
    testImplementation("org.json:json:20240303")
    // Runs the app and draws its screens on the build machine, without a phone.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
