pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "puppet-parent"

// The Hytale plugin keeps the name puppet, so builds that include this one get it for net.civhorizons:puppet
include("puppet", "puppet-gradle-plugin", "puppet-junit")
project(":puppet").projectDir = file("runtime")
project(":puppet-gradle-plugin").projectDir = file("gradle-plugin")
project(":puppet-junit").projectDir = file("junit-engine")
