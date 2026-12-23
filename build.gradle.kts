plugins {
    kotlin("jvm") version "2.3.0" apply false
    id("dev.detekt") version "2.0.0-alpha.8" apply false
}

subprojects {
    version = property("pluginVersion") as String

    repositories {
        mavenCentral()
    }

    plugins.withId("maven-publish") {
        configure<PublishingExtension> {
            repositories {
                maven("https://maven.pkg.github.com/civhorizons/puppet") {
                    name = "GitHubPackages"
                    // GitHubPackagesUsername and GitHubPackagesPassword, from Gradle properties
                    credentials(PasswordCredentials::class)
                }
            }
        }
    }
}
