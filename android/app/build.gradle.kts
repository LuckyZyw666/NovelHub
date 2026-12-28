plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.novelhub.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "com.novelhub.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0-alpha01"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/libtomatocore.so"
    }
}

val sharedAssets by tasks.registering(Sync::class) {
    from("../..") {
        include("desktop.js", "desktop.css", "books.svg", "other.js", "bridge.js")
        into("web")
    }
    from("../../assets") { include("landscape.jpg", "classics.jpg"); into("web") }
    from("../../licenses") { into("licenses") }
    into(layout.buildDirectory.dir("generated/sharedAssets"))
}
android.sourceSets["main"].assets.srcDir(sharedAssets)
tasks.named("preBuild") {
    dependsOn(sharedAssets)
    doFirst {
        check(file("src/main/jniLibs/arm64-v8a/libtomatocore.so").isFile) {
            "Run python android/core.py from the repository root first."
        }
    }
}

dependencies {
    implementation(project(":other-engine"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
