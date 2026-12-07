plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("dev.ondevice.ai:runtime:0.1.0-SNAPSHOT")
    implementation("dev.ondevice.ai:testkit:0.1.0-SNAPSHOT")
}

configurations.configureEach {
    resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}

application {
    mainClass.set("consumer.jvm.MainKt")
}
