import java.io.File
import java.security.MessageDigest
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}
// This opt-in build uses the same Kotlin client with a separate launcher and data sandbox.
val messenger = providers.gradleProperty("signalGroveMessenger").orNull?.toBooleanStrict() ?: false

// Bind the recorded native policy to its reviewed sources and Android build configuration.
// This is a source fingerprint, not an APK/binary digest or a runtime performance claim.
val localRuntimeSourceDigest = MessageDigest.getInstance("SHA-256").apply {
    val inputs = fileTree("src/main/cpp") { include("**/*.cpp", "**/*.h", "**/*.cmake", "CMakeLists.txt") }.files + file("build.gradle.kts")
    inputs.sortedBy { it.relativeTo(projectDir).invariantSeparatorsPath }.forEach {
        update(it.relativeTo(projectDir).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
        update(0.toByte()); update(it.readBytes()); update(0.toByte())
    }
}.digest().joinToString("") { "%02x".format(it) }

android {
    namespace = "org.hermesmobile.app"
    compileSdk = 37
    // Only the full app can publish notifications and host foreground services.
    sourceSets.getByName("main").kotlin.srcDir(if (messenger) "src/messenger/kotlin" else "src/standard/kotlin")
    if (messenger) {
        sourceSets.getByName("main").manifest.srcFile("src/messenger/AndroidManifest.xml")
        // Do not inherit the legacy debug label or its cleartext network policy.
        sourceSets.getByName("debug").manifest.srcFile("src/messenger/debug/AndroidManifest.xml")
        sourceSets.getByName("main").res.srcDir("src/messenger/res")
        sourceSets.getByName("androidTest").manifest.srcFile("src/messenger/test-manifest.xml")
        sourceSets.getByName("androidTest").kotlin.srcDir("src/messenger/androidTest/java")
    } else {
        ndkVersion = "29.0.14206865"
    }
    defaultConfig {
        applicationId = if (messenger) "org.hermesmobile.app.messenger" else "org.hermesmobile.app"
        minSdk = 26
        targetSdk = 37
        versionCode = if (messenger) 135 else providers.gradleProperty("hermesVersionCode").orNull?.toInt()?.also {require(it>0)} ?: 121
        versionName = if (messenger) "1.1.0-beta.19" else providers.gradleProperty("hermesVersionName").orNull ?: "1.1.0-beta.16"
        require(versionName!!.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")))
        buildConfigField("boolean", "MESSENGER", messenger.toString())
        buildConfigField("String", "LOCAL_RUNTIME_SOURCE_SHA256", "\"$localRuntimeSourceDigest\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (!messenger) ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") }
        if (!messenger) externalNativeBuild { cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared") } }
    }
    signingConfigs.getByName("debug") {
        storeFile = file((System.getenv("HERMES_BUILD_HOME") ?: rootProject.file(".local").path) + "/debug.keystore")
    }
    val releaseKey = if (messenger) null else System.getenv("HERMES_RELEASE_KEYSTORE")
    if(!releaseKey.isNullOrBlank()) signingConfigs.create("communityRelease") {
        storeFile=file(releaseKey)
        storePassword=System.getenv("HERMES_RELEASE_STORE_PASSWORD") ?: error("Release password is missing")
        keyAlias=System.getenv("HERMES_RELEASE_KEY_ALIAS") ?: "hermesmobile"
        keyPassword=System.getenv("HERMES_RELEASE_KEY_PASSWORD") ?: storePassword
    }
    buildTypes {
        debug {
            if (!messenger) applicationIdSuffix = ".debug"
            if (!messenger) externalNativeBuild { cmake { arguments += "-DSIGNAL_GROVE_CONTEXT_PROBE=ON" } }
        }
        release { if(!releaseKey.isNullOrBlank()) signingConfig=signingConfigs.getByName("communityRelease"); isMinifyEnabled = false; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true }
    sourceSets.getByName("test").kotlin.srcDir("src/sharedTest/java")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/sharedTest/java")
    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")
    testOptions { unitTests.isReturnDefaultValues = true }
    lint { abortOnError = true; checkReleaseBuilds = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    // CPU variants are loaded only from Android's extracted, signed native-library directory.
    packaging {
        jniLibs.useLegacyPackaging = true
        if (messenger) {
            // The text-only app has no offline transcription or OCR entry points.
            jniLibs.excludes += setOf("**/libvosk.so", "**/libjnidispatch.so", "**/libtesseract.so",
                "**/libleptonica.so", "**/libpngx.so", "**/libjpeg.so")
        }
    }
    // Avoid inflating compressed DEX during cold startup, including instrumentation.
    packaging { dex.useLegacyPackaging = false }
    if (!messenger) externalNativeBuild { cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.31.6"
        buildStagingDirectory = providers.environmentVariable("SIGNAL_GROVE_NATIVE_BUILD_ROOT").orNull?.let { requested ->
            val directory = File(requested).canonicalFile
            require(System.getProperty("os.name").startsWith("Windows") && directory.isAbsolute && directory.path.startsWith("E:\\", ignoreCase = true))
            directory
        } ?: rootProject.layout.buildDirectory.dir("native-cxx").get().asFile
    } }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.compose.ui:ui-tooling-preview")
    if (!messenger) debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.navigation:navigation-compose:2.10.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    // Compose test tooling otherwise brings Espresso 3.5, whose input injection fails on API 37.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.work:work-testing:2.12.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    if (!messenger) debugImplementation("androidx.compose.ui:ui-test-manifest")
}


// Custom debug key location prevents Android's default user-profile signing material.
val debugKey = android.signingConfigs.getByName("debug").storeFile!!
val prepareDebugKeystore = tasks.register("prepareDebugKeystore") {
    doLast {
        if (!debugKey.exists()) {
            debugKey.parentFile.mkdirs()
            val executable = File(System.getProperty("java.home"), "bin/keytool" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
            val process = ProcessBuilder(executable.path, "-genkeypair", "-keystore", debugKey.path,
                "-storetype", "JKS", "-storepass", "android", "-keypass", "android", "-alias", "androiddebugkey",
                "-dname", "CN=Android Debug,O=Android,C=US", "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000").inheritIO().start()
            check(process.waitFor() == 0) { "Could not create debug signing key" }
        }
    }
}
tasks.matching { it.name == "validateSigningDebug" || it.name == "validateSigningDebugAndroidTest" }.configureEach { dependsOn(prepareDebugKeystore) }
