// Recall's tests that need a device: scripts/recall-check.sh runs them on the emulator. They have
// a module of their own because the Light SDK's plugin keeps instrumentation out of :tool. A plain
// Instrumentation, so they need no test libraries. Nothing here ships in Recall.
plugins {
    id("com.android.test")
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.dvdutch.recall.devicetests"
    compileSdk = rootProject.ext["compileSdk"] as Int
    targetProjectPath = ":tool"

    defaultConfig {
        minSdk = rootProject.ext["minSdk"] as Int
        targetSdk = rootProject.ext["targetSdk"] as Int
        testInstrumentationRunner = "com.dvdutch.recall.devicetests.AccentsOnDevice"
    }

    // Android only lets a test into an app signed with the same key, here :tool's debug one.
    signingConfigs.named("debug") {
        storeFile = file("../sdk/keys/lightsdk-dev.jks")
        storePassword = "android"
        keyAlias = "lightsdk-dev"
        keyPassword = "android"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(rootProject.ext["jvmTarget"] as String)
        targetCompatibility = JavaVersion.toVersion(rootProject.ext["jvmTarget"] as String)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(rootProject.ext["jvmTarget"] as String))
    }
}

dependencies {
    // Compose, to compile against. On the device, the tests run inside Recall, which has it.
    compileOnly(project(":sdk:client"))
}

// The PR check has no emulator to run these on. Compiling them there keeps them in step with Recall.
tasks.named("check") { dependsOn("compileDebugKotlin") }
