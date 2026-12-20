// A tiny Hytale plugin that uses Puppet, built against this repository's Puppet: an example to copy, and Puppet's
// own smoke test (./gradlew -p example runScenarios)
pluginManagement {
    includeBuild("..")
    plugins {
        kotlin("jvm") version "2.3.0"
    }
    // TODO: Remove this once Detekt 2.0.0-alpha.2 is available
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "dev.detekt") {
                useModule("dev.detekt:detekt-gradle-plugin:${requested.version}")
            }
        }
    }
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven("https://central.sonatype.com/repository/maven-snapshots/")
    }
}

rootProject.name = "puppet-example"

includeBuild("..")
