package net.civhorizons.puppet.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Property
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import java.util.Properties

/**
 * Settings for the Puppet Gradle plugin.
 */
abstract class PuppetExtension {
    /**
     * The version of the Puppet plugin to load and compile scenarios against.
     */
    abstract val version: Property<String>
}

/**
 * Sets a Hytale plugin's build up for Puppet. Scenarios go in the `scenario` source set (`src/scenario`), which
 * compiles against the plugin and Puppet. hytale-tools' `runServer` then loads Puppet and the scenarios too.
 * None of it is part of the plugin's jar.
 */
class PuppetGradlePlugin : Plugin<Project> {

    override fun apply(project: Project) {
        project.pluginManager.apply(JavaPlugin::class.java)
        val extension = project.extensions.create("puppet", PuppetExtension::class.java)
        extension.version.convention(ownVersion())
        val coordinates = extension.version.map { "$GROUP:$NAME:$it" }

        val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
        val main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
        val scenario = sourceSets.create(SCENARIO) {
            it.compileClasspath += main.output + main.compileClasspath
        }
        project.dependencies.addProvider(scenario.implementationConfigurationName, coordinates)

        // runServer gets Puppet's class and resource folders, not its jar. The server gives a plugin jar its own
        // class loader, and then Puppet couldn't see the scenarios.
        val runtime = project.configurations.create("puppet") {
            it.isCanBeConsumed = false
            it.isTransitive = false
        }
        project.dependencies.addProvider(runtime.name, coordinates)

        project.pluginManager.withPlugin(HYTALE_TOOLS) {
            project.tasks.withType(JavaExec::class.java).matching { it.name == RUN_SERVER }.configureEach {
                it.classpath(
                    folders(project, runtime, LibraryElements.CLASSES),
                    folders(project, runtime, LibraryElements.RESOURCES),
                    scenario.output,
                )
            }
        }
        project.afterEvaluate {
            if (!it.pluginManager.hasPlugin(HYTALE_TOOLS)) {
                it.logger.warn("Puppet: $HYTALE_TOOLS isn't applied, so no dev server will load Puppet")
            }
        }
    }

    private fun folders(project: Project, configuration: Configuration, elements: String): FileCollection =
        configuration.incoming.artifactView { view ->
            view.attributes {
                it.attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
                it.attribute(
                    LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                    project.objects.named(LibraryElements::class.java, elements),
                )
            }
        }.files

    private fun ownVersion(): String {
        val properties = Properties()
        javaClass.getResourceAsStream("/puppet-gradle-plugin.properties")?.use(properties::load)
        return properties.getProperty("version") ?: error("The Puppet Gradle plugin doesn't know its version")
    }

    private companion object {
        const val GROUP = "net.civhorizons"
        const val NAME = "puppet"
        const val SCENARIO = "scenario"
        const val RUN_SERVER = "runServer"
        const val HYTALE_TOOLS = "com.azuredoom.hytale-tools"
    }
}
