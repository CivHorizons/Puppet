plugins {
    kotlin("jvm") version "2.3.0" apply false
    id("dev.detekt") version "main-SNAPSHOT" apply false
}

subprojects {
    repositories {
        mavenCentral()
        // TODO: Remove this once Detekt 2.0.0-alpha.2 is available
        maven("https://central.sonatype.com/repository/maven-snapshots/")
    }
}
