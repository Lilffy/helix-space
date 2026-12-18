plugins {
    id("com.android.application")
}

android {
    namespace = "com.wind.notes"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wind.notes"
        minSdk = 26
        targetSdk = 35
        versionCode = 465
        versionName = "1.8.248"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../../debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            java.srcDirs("../../src/android/app/src/main/java")
        }
    }
}

val syncWebAssets by tasks.registering(Copy::class) {
    from("../../src") {
        include(
            "index.html",
            "browser-home.html",
            "app.css",
            "store.js",
            "clipper.js",
            "ink-core.js",
            "ink.js",
            "app.js"
        )
    }
    into("src/main/assets/www")
}

tasks.named("preBuild") {
    dependsOn(syncWebAssets)
}

dependencies {
    implementation("androidx.ink:ink-authoring:1.0.0")
    implementation("androidx.ink:ink-brush:1.0.0")
    implementation("androidx.ink:ink-strokes:1.0.0")
    implementation("androidx.ink:ink-geometry:1.0.0")
    implementation("androidx.ink:ink-rendering:1.0.0")
    implementation("androidx.input:input-motionprediction:1.0.0-beta05")
}
