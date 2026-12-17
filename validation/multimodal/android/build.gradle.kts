plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ktlint)
}

android {
    namespace = "dev.ondevice.ai.experiment.vision"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.ondevice.ai.experiment.vision"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "vision-experiment"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters += "arm64-v8a"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources.noCompress += "litertlm"
}

kotlin {
    jvmToolchain(17)
}

// The pinned upstream AAR uses Java 25 class files, including in host tests.
tasks.withType<Test>().configureEach {
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
}

dependencies {
    implementation(libs.litertlm.android)
    implementation(libs.guava.android)
    implementation(libs.serialization.json)
    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:${libs.versions.coroutines.get()}")
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.coroutines.test)
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation(kotlin("test-junit"))
    constraints {
        implementation("androidx.fragment:fragment:1.8.9") {
            because("The image picker requires Activity Result compatible transitive Fragment APIs")
        }
    }
}
