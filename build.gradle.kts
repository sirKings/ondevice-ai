plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.sqldelight) apply false
    alias(libs.plugins.android.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.google.services) apply false
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.kover)
}

allprojects {
    group = "dev.ondevice.ai"
    version = "0.1.0-SNAPSHOT"
}

tasks.named("check") {
    dependsOn(subprojects.map { "${it.path}:check" })
    dependsOn("koverVerify")
}

dependencies {
    kover(project(":core"))
    kover(project(":routing"))
    kover(project(":runtime"))
    kover(project(":apple-bindings"))
    kover(project(":testkit"))
    kover(project(":adapter-apple"))
    kover(project(":adapter-gemini"))
    kover(project(":adapter-gemini-firebase"))
    kover(project(":adapter-mlkit"))
    kover(project(":model-management"))
    kover(project(":local-resources"))
    kover(project(":adapter-litert"))
    kover(project(":structured-output"))
    kover(project(":sessions"))
    kover(project(":session-storage-sqldelight"))
    kover(project(":retrieval"))
    kover(project(":retrieval-storage-sqldelight"))
    kover(project(":embedding-tokenizer"))
    kover(project(":adapter-onnx"))
}

kover {
    reports {
        filters {
            excludes {
                // SQLDelight-generated row and query implementations; the handwritten store remains measured.
                classes("dev.ondevice.ai.sessions.sqldelight.internal.*")
                classes("dev.ondevice.ai.retrieval.sqldelight.internal.*")
            }
        }
        total {
            verify {
                rule {
                    minBound(90)
                }
            }
        }
    }
}
