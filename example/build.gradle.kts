plugins {
    kotlin("jvm")
    id("com.azuredoom.hytale-tools") version "1.0.54"
    id("net.civhorizons.puppet")
}

group = "net.civhorizons"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

hytaleTools {
    javaVersion = 25
    hytaleVersion = "0.8.3"
    patchline = "release"

    manifestGroup = "CivHorizons"
    modId = "PuppetExample"
    mainClass = "net.civhorizons.puppet.example.ExamplePlugin"
    modCredits = "SoundTech"
    includesPack = false

    manifestDependencies = ""
    bundleAssetEditorRuntime = false
}

// The class that lists the scenario suites, in src/scenario
puppet {
    catalog = "net.civhorizons.puppet.example.ExampleScenarios"
    // Ports of its own, so it can run beside another plugin's dev server
    port = 7791
}

tasks.named<com.azuredoom.gradle.hytale.RunServerTask>("runServer") {
    serverArgs.addAll("--bind", "0.0.0.0:5521")
}
