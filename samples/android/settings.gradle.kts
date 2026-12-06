pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "ondevice-ai-sample"
include(":app")
includeBuild("../..") {
    dependencySubstitution {
        listOf(
            "core", "routing", "runtime", "adapter-mlkit", "adapter-litert", "adapter-onnx",
            "sessions", "session-storage-sqldelight", "structured-output", "local-resources",
            "retrieval", "retrieval-storage-sqldelight", "embedding-tokenizer",
        ).forEach { name ->
            substitute(module("dev.ondevice.ai:$name")).using(project(":$name"))
        }
    }
}
