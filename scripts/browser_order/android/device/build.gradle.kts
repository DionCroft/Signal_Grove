plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// This file belongs only to a new, disposable lab project. No production signing or native models.
val messenger = false
android {
    namespace = "org.hermesmobile.app"
    compileSdk = 37
    defaultConfig {
        applicationId = "org.hermesmobile.app.browserlab"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0-lab"
        buildConfigField("boolean", "MESSENGER", "false")
        buildConfigField("String", "LOCAL_RUNTIME_SOURCE_SHA256", "\"lab-no-runtime\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs.getByName("debug") {
        storeFile = file(requireNotNull(System.getenv("HERMES_BUILD_HOME")) + "/debug.keystore")
    }
    sourceSets.getByName("main").kotlin.srcDir("src/standard/kotlin")
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs.excludes += "**/*.so"
    }
}
androidComponents { beforeVariants(selector().withBuildType("release")) { it.enable = false } }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
// prepare_android_lab.py supplies the app's pinned dependencies and debug key preparation here.
