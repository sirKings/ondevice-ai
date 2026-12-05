plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kover)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
    jvm()
    android {
        namespace = "dev.ondevice.ai.retrieval.sqldelight"
        compileSdk = 36
        minSdk = 24
        withHostTestBuilder {}.configure {}
    }
    iosArm64()
    iosSimulatorArm64()

    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {
        filters.exclude.byNames.add("dev.ondevice.ai.retrieval.sqldelight.internal.**")
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":retrieval"))
            api(libs.sqldelight.runtime)
            implementation(libs.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.sqldelight.sqlite.driver)
        }
        iosMain.dependencies {
            implementation(libs.sqldelight.native.driver)
        }
    }
}

sqldelight {
    databases {
        create("RetrievalDatabase") {
            packageName.set("dev.ondevice.ai.retrieval.sqldelight.internal")
            verifyMigrations.set(true)
            schemaOutputDirectory.set(file("src/commonMain/sqldelight/schema"))
        }
    }
}

ktlint {
    filter {
        exclude { it.file.invariantSeparatorsPath.contains("build/generated/sqldelight/") }
    }
}
