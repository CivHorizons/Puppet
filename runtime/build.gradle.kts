// The Puppet plugin: puppet players and scenario tests for a local dev server. Never install it on a real server.
// The Puppet Gradle plugin (gradle-plugin/) puts it on a plugin's dev server and its scenarios compile against it.
plugins {
    kotlin("jvm")
    id("dev.detekt")
}

repositories {
    maven("https://maven.hytale.com/release")
}

dependencies {
    compileOnly("com.hypixel.hytale:Server:0.8.2")
}

kotlin {
    jvmToolchain(25)
}
