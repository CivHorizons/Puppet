// A JUnit Platform engine that runs Puppet scenarios on the running dev server, so Gradle and IDEs show them as tests
plugins {
    kotlin("jvm")
    id("dev.detekt")
    `maven-publish`
}

dependencies {
    api("org.junit.platform:junit-platform-engine:1.11.4")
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
