import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

val versions = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val rulesFile = file("src/main/assets/rules/main.json")
val generateRulesMeta by tasks.registering {
    inputs.file(rulesFile)
    inputs.file(rootProject.file("version.properties"))
    val output = layout.buildDirectory.dir("generated/rulesAssets")
    outputs.dir(output)
    doLast {
        val data = rulesFile.readBytes()
        val meta = mapOf(
            "schemaVersion" to versions.getProperty("rulesSchemaVersion").toInt(),
            "rulesVersion" to versions.getProperty("rulesVersion").toInt(),
            "sha256" to MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) },
            "count" to (JsonSlurper().parse(data) as List<*>).size,
            "source" to "bundled"
        )
        output.get().file("rules/meta.json").asFile.apply {
            parentFile.mkdirs()
            writeText(JsonOutput.toJson(meta))
        }
    }
}

android {
    namespace = "com.novelhub.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "com.novelhub.android"
        minSdk = 26
        targetSdk = 35
        versionCode = versions.getProperty("versionCode").toInt()
        versionName = versions.getProperty("versionName")
        manifestPlaceholders["appLabel"] = "NovelHub"
        ndk { abiFilters += "arm64-v8a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        debug {
            if (providers.gradleProperty("sideBySide").orNull == "true") {
                applicationIdSuffix = ".debug"
                versionNameSuffix = "-debug"
                manifestPlaceholders["appLabel"] = "NovelHub 测试版"
            }
        }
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
android.sourceSets["main"].assets.srcDir(generateRulesMeta)
tasks.named("preBuild") {
    dependsOn(sharedAssets, generateRulesMeta)
    doFirst {
        check(file("src/main/jniLibs/arm64-v8a/libtomatocore.so").isFile) {
            "Run python android/core.py from the repository root first."
        }
    }
}

dependencies {
    implementation(project(":other-engine"))
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
