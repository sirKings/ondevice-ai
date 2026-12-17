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
include(":adapter-apple-ios", ":adapter-onnx-ios", ":adapter-litert-ios")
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
include(":sample-cmp-shared", ":sample-cmp-android")
project(":sample-cmp-shared").projectDir = file("samples/cmp/shared")
project(":sample-cmp-android").projectDir = file("samples/cmp/androidApp")
include(":experiment-vision-android")
project(":experiment-vision-android").projectDir = file("validation/multimodal/android")
