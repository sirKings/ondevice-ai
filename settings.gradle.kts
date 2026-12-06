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

rootProject.name = "ondevice-ai"
include(":core", ":routing", ":runtime", ":testkit")
include(":adapter-apple")
include(":adapter-gemini", ":adapter-mlkit")
include(":adapter-gemini-firebase")
include(":model-management")
include(":local-resources", ":adapter-litert", ":apple-bindings")
include(":structured-output")
include(":sessions", ":session-storage-sqldelight")
include(":retrieval", ":retrieval-storage-sqldelight")
include(":embedding-tokenizer", ":adapter-onnx")
include(":sample-android")
project(":sample-android").projectDir = file("samples/android/app")
