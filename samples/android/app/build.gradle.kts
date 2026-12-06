plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jlleitschuh.gradle.ktlint")
}

val sampleModelTests = providers.gradleProperty("sampleModelTests").map { it.toBooleanStrict() }.getOrElse(false)
val sampleAbi = providers.gradleProperty("sampleAbi").orNull
require(sampleAbi == null || sampleAbi in setOf("arm64-v8a", "x86_64")) { "Unsupported sample ABI" }

android {
    namespace = "dev.ondevice.ai.sample"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-sample"
        testInstrumentationRunner = "dev.ondevice.ai.sample.SampleTestRunner"
        testInstrumentationRunnerArguments["disableAnalytics"] = "true"
        ndk.abiFilters += if (sampleAbi == null) listOf("arm64-v8a", "x86_64") else listOf(sampleAbi)
    }
    flavorDimensions += "audience"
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
    if (sampleModelTests) {
        sourceSets.getByName("androidTest").assets.directories += "build/deviceTestAssets"
        sourceSets.getByName("androidTest").kotlin.directories += "src/modelAcceptance/kotlin"
    }
}

kotlin {
    jvmToolchain(17)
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
        "sessions",
        "session-storage-sqldelight",
        "structured-output",
        "retrieval-storage-sqldelight",
    ).forEach { implementation("dev.ondevice.ai:$it:0.1.0-SNAPSHOT") }
    implementation("app.cash.sqldelight:android-driver:2.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.02.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Compose UI testing 1.10.4 declares Espresso 3.5.0; 3.7.0 fixes API 37 input injection.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
}
