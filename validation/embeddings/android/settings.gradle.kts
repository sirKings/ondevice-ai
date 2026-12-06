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

rootProject.name = "ondevice-embedding-device-validation"
include(":app")
includeBuild("../../..") {
    dependencySubstitution {
        substitute(module("dev.ondevice.ai:adapter-onnx")).using(project(":adapter-onnx"))
    }
}
