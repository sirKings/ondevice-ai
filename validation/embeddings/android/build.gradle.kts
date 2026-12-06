// Align AGP's built-in Kotlin compiler with the library's public metadata.
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.3.1" apply false
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0" apply false
}
