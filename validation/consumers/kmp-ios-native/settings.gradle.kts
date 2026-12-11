pluginManagement {
    repositories {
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
                    name = "selectedOnDeviceAi"
                    url = uri("@@SDK_REPOSITORY@@")
                }
            }
            filter { includeGroup("@@SDK_GROUP@@") }
        }
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("version-catalog.toml")) }
    }
}

rootProject.name = "independent-kmp-ios-native-consumer"
