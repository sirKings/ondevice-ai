plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
}

val sampleModelTests = providers.gradleProperty("sampleModelTests").map { it.toBooleanStrict() }.getOrElse(false)
val sampleLargerModelTests = providers.gradleProperty("sampleLargerModelTests").map { it.toBooleanStrict() }.getOrElse(false)
val sampleBenchmarkTests = providers.gradleProperty("sampleBenchmarkTests").map { it.toBooleanStrict() }.getOrElse(false)
require(listOf(sampleModelTests, sampleLargerModelTests, sampleBenchmarkTests).count { it } <= 1) {
    "Select one model acceptance profile per test APK"
}
val sampleAbi = providers.gradleProperty("sampleAbi").orNull
require(sampleAbi == null || sampleAbi in setOf("arm64-v8a", "x86_64")) { "Unsupported sample ABI" }
val geminiModel = providers.gradleProperty("sampleGeminiModel").getOrElse("gemini-3.5-flash-lite")
require(geminiModel.matches(Regex("gemini-[A-Za-z0-9][A-Za-z0-9._-]{0,119}"))) { "Unsupported Gemini model identifier" }

// An unconfigured checkout still builds. Only the demo flavor consumes project configuration.
if (file("src/demo/google-services.json").isFile) {
    apply(plugin = "com.google.gms.google-services")
    tasks
        .matching {
            (it.name.startsWith("processAutomation") || it.name.startsWith("processQwen")) && it.name.endsWith("GoogleServices")
        }.configureEach {
            enabled = false
        }
}

android {
    namespace = "dev.ondevice.ai.sample"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-sample"
        buildConfigField("String", "GEMINI_MODEL", "\"$geminiModel\"")
        testInstrumentationRunner = "dev.ondevice.ai.sample.SampleTestRunner"
        testInstrumentationRunnerArguments["disableAnalytics"] = "true"
        ndk.abiFilters += if (sampleAbi == null) listOf("arm64-v8a", "x86_64") else listOf(sampleAbi)
    }
    flavorDimensions += "audience"
    testBuildType = if (sampleBenchmarkTests) "benchmark" else "debug"
    buildTypes {
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += "release"
        }
    }
    productFlavors {
        create("demo") {
            dimension = "audience"
            resValue("string", "app_name", "OnDevice AI Lab")
            buildConfigField("boolean", "TEST_HOST", "false")
        }
        create("automation") {
            dimension = "audience"
            applicationIdSuffix = ".testhost"
            resValue("string", "app_name", "OnDevice AI Lab Tests")
            buildConfigField("boolean", "TEST_HOST", "true")
        }
        create("qwen") {
            dimension = "audience"
            applicationIdSuffix = ".qwen"
            resValue("string", "app_name", "OnDevice AI Qwen")
            buildConfigField("boolean", "TEST_HOST", "false")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources.noCompress += listOf("zip", "litertlm", "onnx")
    sourceSets.getByName("qwen").assets.directories += "build/qwenAssets"
    sourceSets.getByName("benchmark").kotlin.directories += "src/release/kotlin"
    if (sampleModelTests) {
        sourceSets.getByName("androidTest").assets.directories += "build/deviceTestAssets"
        sourceSets.getByName("androidTest").kotlin.directories += "src/modelAcceptance/kotlin"
    }
    if (sampleLargerModelTests) {
        sourceSets.getByName("androidTest").assets.directories += "build/largerModelTestAssets"
        sourceSets.getByName("androidTest").kotlin.directories += "src/largerModelAcceptance/kotlin"
    }
    if (sampleBenchmarkTests) {
        sourceSets.getByName("androidTest").assets.directories += "build/benchmarkTestAssets"
        sourceSets.getByName("androidTest").kotlin.directories += "src/benchmarkAcceptance/kotlin"
        sourceSets.getByName("androidTest").java.srcDir("src/benchmarkAcceptance/java")
        sourceSets.getByName("androidTest").res.directories += "src/benchmarkAcceptance/res"
        sourceSets.getByName("androidTest").manifest.srcFile("src/benchmarkAcceptance/AndroidManifest.xml")
    }
}

configurations.named("benchmarkImplementation") {
    extendsFrom(configurations.getByName("releaseImplementation"))
}

kotlin {
    jvmToolchain(17)
}

val prepareQwenModelMetadata by tasks.registering(Sync::class) {
    from(rootProject.file("validation/text-models/qwen2.5-1.5b-int8.lock.json")) {
        rename { "larger-model.lock.json" }
    }
    into(layout.buildDirectory.dir("qwenAssets"))
}
tasks.matching { it.name.startsWith("mergeQwen") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(prepareQwenModelMetadata)
}

tasks.withType<Test>().configureEach {
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")
    listOf(
        "runtime",
        "adapter-mlkit",
        "adapter-litert",
        "adapter-onnx",
        "adapter-gemini-firebase",
        "sessions",
        "session-storage-sqldelight",
        "structured-output",
        "retrieval-storage-sqldelight",
    ).forEach { implementation(project(":$it")) }
    implementation("app.cash.sqldelight:android-driver:${libs.versions.sqldelight.get()}")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:${libs.versions.coroutines.get()}")
    implementation(libs.serialization.json)
    implementation(platform(libs.firebase.bom))
    debugImplementation("com.google.firebase:firebase-appcheck-debug")
    releaseImplementation("com.google.firebase:firebase-appcheck-playintegrity")

    testImplementation(kotlin("test-junit"))
    testImplementation(libs.coroutines.test)
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Compose UI testing 1.10.4 declares Espresso 3.5.0; 3.7.0 fixes API 37 input injection.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation(kotlin("test-junit"))
}
