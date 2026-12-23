import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// The Puppet Gradle plugin: adds the scenario source set and loads Puppet and the scenarios on runServer
plugins {
    `java-gradle-plugin`
    kotlin("jvm")
    id("dev.detekt")
    `maven-publish`
}

dependencies {
    // Only to set compiler options on the scenario compile, when the Kotlin plugin is applied
    compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.3.0")
}

gradlePlugin {
    plugins {
        create("puppet") {
            id = "net.civhorizons.puppet"
            implementationClass = "net.civhorizons.puppet.gradle.PuppetGradlePlugin"
        }
    }
}

// It runs inside Gradle, so it targets an older JVM and the Kotlin that Gradle bundles
java {
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    coreLibrariesVersion = "2.1.0"
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        apiVersion = KotlinVersion.KOTLIN_2_1
        languageVersion = KotlinVersion.KOTLIN_2_1
    }
}

tasks.processResources {
    val coordinates = mapOf("group" to project.group.toString(), "version" to project.version.toString())
    inputs.properties(coordinates)
    filesMatching("puppet-gradle-plugin.properties") { expand(coordinates) }
}
