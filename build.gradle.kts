plugins {
    kotlin("jvm") version "2.3.0" apply false
    id("dev.detekt") version "2.0.0-alpha.8" apply false
}

subprojects {
    if (version == Project.DEFAULT_VERSION) version = property("pluginVersion") as String

    repositories {
        mavenCentral()
    }
}
