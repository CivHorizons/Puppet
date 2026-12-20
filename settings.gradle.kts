pluginManagement {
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

rootProject.name = "puppet-parent"

// The Hytale plugin keeps the name puppet, so builds that include this one get it for net.civhorizons:puppet
include("puppet", "gradle-plugin", "puppet-junit")
project(":puppet").projectDir = file("runtime")
project(":puppet-junit").projectDir = file("junit-engine")
