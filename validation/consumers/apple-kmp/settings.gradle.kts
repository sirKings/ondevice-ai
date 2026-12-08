pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

val consumerSdkGroup = providers.gradleProperty("consumerSdkGroup").getOrElse("io.github.sirkings.ondeviceai")
val stagingRepository =
    file(providers.gradleProperty("consumerStagingDirectory").getOrElse("../../../build/maven-staging-alpha"))
check(stagingRepository.isDirectory) {
    "Stage the chosen release coordinates before building this independent consumer: $stagingRepository"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "stagedOnDeviceAi"
                    url = uri(stagingRepository)
                }
            }
            filter { includeGroup(consumerSdkGroup) }
        }
        google()
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../../../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "ondevice-ai-apple-kmp-consumer"
