// A tiny Hytale plugin that uses Puppet, built against this repository's Puppet: an example to copy, and Puppet's
// own smoke test (./gradlew -p example runScenarios)
pluginManagement {
    includeBuild("..")
    plugins {
        kotlin("jvm") version "2.3.0"
    }
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "puppet-example"

includeBuild("..")
