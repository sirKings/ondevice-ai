plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    jvm()
    android {
        namespace = "dev.ondevice.ai.onnx"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}.configure {}
    }
    iosArm64()
    iosSimulatorArm64()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    sourceSets {
        commonMain.dependencies {
            api(project(":retrieval"))
            api(project(":embedding-tokenizer"))
            api(project(":local-resources"))
            implementation(libs.okio.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.onnxruntime.android)
        }
        getByName("androidHostTest") {
            dependencies {
                implementation(libs.onnxruntime.jvm)
            }
            resources.srcDir(rootProject.file("native-test-fixtures/onnx"))
        }
    }
}
