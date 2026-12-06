plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

val embeddingAcceptanceEnabled =
    providers.gradleProperty("embeddingAcceptance").map { it.toBooleanStrict() }.getOrElse(false)

tasks.withType<Test>().configureEach {
    if (embeddingAcceptanceEnabled && name == "testAndroidHostTest") {
        val validation = rootProject.layout.projectDirectory.dir("validation/embeddings")
        systemProperty("ondevice.embedding.validation", validation.asFile.absolutePath)
        inputs.files(
            validation.file("assets.lock.json"),
            validation.file("corpus.json"),
            validation.file("reference.json"),
        )
        inputs.dir(validation.dir("build/assets"))
    }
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
                if (embeddingAcceptanceEnabled) implementation(libs.serialization.json)
            }
            resources.srcDir(rootProject.file("native-test-fixtures/onnx"))
            if (embeddingAcceptanceEnabled) kotlin.srcDir("src/embeddingAcceptance/kotlin")
        }
    }
}
