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
        exclusiveContent {
            forRepository {
                maven {
                    name = "stagedOnDeviceAi"
                    url = uri("../../../build/maven-staging")
                }
            }
            filter { includeGroup("dev.ondevice.ai") }
        }
        google()
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../../../gradle/libs.versions.toml")) }
    }
}

check(file("../../../build/maven-staging").isDirectory) { "Run the repository's stageLibraries task before this consumer smoke build." }
rootProject.name = "ondevice-ai-android-consumer-smoke"
