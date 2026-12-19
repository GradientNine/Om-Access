import java.util.Properties

/*
 * the Android app. no support libraries (no AndroidX, no Compose): plain platform views and the camera code in :core.
 * one library: ZXing's core, for reading the QR code on the camera's Wi-Fi screen (only its QR reader is kept).
 * release builds are shrunk and optimised by R8, so the APK carries only the code it uses.
 * Android 10 (API 29) and up: every phone and tablet from about 2020 on.
 */
plugins {
    id("com.android.application")
    kotlin("android")
}

// The release key isn't in this repo. It lives in the owner's private repo, cloned next to this one as
// ../om-access-private (or wherever OM_ACCESS_KEYS points). Without it, a release build is signed with the debug key.
val keyDir = rootProject.file(System.getenv("OM_ACCESS_KEYS") ?: "../om-access-private")
val keys = Properties().apply {
    File(keyDir, "keystore.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

android {
    namespace = "app.omaccess"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.omaccess"
        minSdk = 29
        targetSdk = 35
        versionCode = 15
        versionName = "1.0"
    }

    signingConfigs {
        if (keys.getProperty("storeFile") != null) create("release") {
            storeFile = File(keyDir, keys.getProperty("storeFile"))
            storePassword = keys.getProperty("storePassword")
            keyAlias = keys.getProperty("keyAlias")
            keyPassword = keys.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/*.version", "kotlin/**", "DebugProbesKt.bin", "kotlin-tooling-metadata.json")
    }
    // no Google Play dependency metadata block in the APK: nothing reads it for a sideloaded app
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("robolectric.graphicsMode", "NATIVE") }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = true
    }
}

// Robolectric's copies of Android, fetched by Gradle (its own downloader doesn't go through every proxy) and gathered
// into one folder for the tests to use offline. one per version whose code paths differ in the app: 10 (the oldest
// supported, old edge-to-edge flags), 11 (the newer edge-to-edge call), 13 (the notification permission), 15 (target)
// (one configuration each: in a single one Gradle would treat them as versions of one library and keep only the newest)
val robolectricAndroid = listOf("10-robolectric-5803371", "11-robolectric-6757853", "13-robolectric-9030017", "15-robolectric-12650502")
    .map { v ->
        configurations.create("robolectricAndroid" + v.substringBefore('-')).also {
            dependencies.add(it.name, "org.robolectric:android-all-instrumented:$v-i7")
        }
    }
val robolectricJars = tasks.register<Sync>("robolectricJars") {
    from(robolectricAndroid)
    into(layout.buildDirectory.dir("robolectric"))
}

tasks.withType<Test>().configureEach {
    dependsOn(robolectricJars)
    val dir = layout.buildDirectory.dir("robolectric")
    doFirst {
        systemProperty("robolectric.offline", "true")
        systemProperty("robolectric.dependency.dir", dir.get().asFile.path)
    }
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.zxing:core:3.5.3")
    // tests only (never in the APK): Robolectric runs the app on the computer, drawing for real, against sim/
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
