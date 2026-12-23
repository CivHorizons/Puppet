// The Puppet plugin: puppet players and scenario tests for a local dev server. Never install it on a real server.
// The Puppet Gradle plugin (gradle-plugin/) puts it on a plugin's dev server and its scenarios compile against it.
plugins {
    kotlin("jvm")
    id("dev.detekt")
    `maven-publish`
}

repositories {
    maven("https://maven.hytale.com/release")
}

dependencies {
    compileOnly("com.hypixel.hytale:Server:0.8.3")
    // Only for @Testable, which tells IDEs that suites run as tests; the server never needs it
    compileOnly("org.junit.platform:junit-platform-commons:1.11.4")
}

kotlin {
    jvmToolchain(25)
}

java {
    withSourcesJar()
}

publishing {
    publications {
        register<MavenPublication>("maven") { from(components["java"]) }
    }
}

tasks.processResources {
    val pluginVersion = providers.gradleProperty("pluginVersion").get()
    inputs.property("version", pluginVersion)
    filesMatching("manifest.json") { expand("version" to pluginVersion) }
}
