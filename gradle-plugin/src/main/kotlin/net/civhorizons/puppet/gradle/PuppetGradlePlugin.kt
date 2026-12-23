package net.civhorizons.puppet.gradle

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Property
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.plugins.ide.idea.model.IdeaModel
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Settings for the Puppet Gradle plugin.
 */
abstract class PuppetExtension {
    /**
     * The version of the Puppet plugin to load and compile scenarios against.
     */
    abstract val version: Property<String>

    /**
     * The fully qualified name of the plugin's `ScenarioCatalog` class.
     */
    abstract val catalog: Property<String>

    /**
     * The Puppet control endpoint's port. 7790 by default, or the `PUPPET_PORT` environment variable.
     */
    abstract val port: Property<Int>

    /**
     * How many scenarios `runScenarios` and `scenarioTest` run at once. 1 by default; `-Ppuppet.parallel=N` overrides
     * it.
     */
    abstract val parallel: Property<Int>
}

/**
 * Sets a Hytale plugin's build up for Puppet. Scenarios go in the `scenario` source set (`src/scenario`), which
 * compiles against the plugin and Puppet, and `puppet { catalog = "..." }` names the class that lists their suites.
 * hytale-tools' `runServer` then loads Puppet and the scenarios too. None of it is part of the plugin's jar.
 *
 * The scenarios load in a class loader of their own, so recompiling them (`./gradlew compileScenarioKotlin`) is
 * enough for the running server to pick them up, without a restart.
 *
 * Tasks:
 * - `scenarioTest`: runs the scenarios as JUnit tests, so the IDE shows them in its test runner and `--tests` picks
 *   some. With no dev server up, `runServer` runs the picked scenarios headless first and the tests report that.
 * - `runScenarios`: runs every scenario, on the dev server if one is up, or else on a server started for them and
 *   stopped afterwards, and fails if any fails. For CI.
 */
@Suppress("TooManyFunctions")
class PuppetGradlePlugin : Plugin<Project> {

    override fun apply(project: Project) {
        project.pluginManager.apply(JavaPlugin::class.java)
        val extension = project.extensions.create("puppet", PuppetExtension::class.java)
        val own = ownCoordinates()
        val group = own.getProperty("group")
        extension.version.convention(own.getProperty("version"))
        extension.port.convention(System.getenv(PORT_VARIABLE)?.toIntOrNull() ?: DEFAULT_PORT)
        extension.parallel.convention(
            project.providers.gradleProperty("puppet.parallel").map { it.toInt() }.orElse(1),
        )
        val coordinates = extension.version.map { "$group:$NAME:$it" }

        val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
        val main = sourceSets.getByName(SourceSet.MAIN_SOURCE_SET_NAME)
        val scenario = sourceSets.create(SCENARIO) {
            it.compileClasspath += main.output + main.compileClasspath
        }
        project.dependencies.addProvider(scenario.implementationConfigurationName, coordinates)
        // For @Testable on ScenarioSuite: IDEs see suites as tests only if they can resolve it
        project.dependencies.add(
            scenario.compileOnlyConfigurationName,
            "org.junit.platform:junit-platform-commons:$JUNIT_PLATFORM",
        )

        // runServer gets Puppet's class and resource folders, not its jar. The server gives a plugin jar its own
        // class loader, and then Puppet couldn't see the scenarios.
        val runtime = project.configurations.create("puppet") {
            it.isCanBeConsumed = false
            it.isTransitive = false
        }
        project.dependencies.addProvider(runtime.name, coordinates)

        failOnShadowedSteps(project)
        markScenariosAsTests(project, scenario)
        registerScenarioTest(project, extension, scenario, main, group)

        val plan = ServerPlan()
        project.pluginManager.withPlugin(HYTALE_TOOLS) {
            configureRunServer(project, extension, runtime, scenario, plan)
            registerRunScenarios(project, extension, plan)
        }
        project.afterEvaluate {
            if (!it.pluginManager.hasPlugin(HYTALE_TOOLS)) {
                it.logger.warn("Puppet: $HYTALE_TOOLS isn't applied, so no dev server will load Puppet")
            }
            if (!extension.catalog.isPresent) {
                it.logger.warn("Puppet: puppet.catalog isn't set, so there will be no scenarios")
            }
        }
    }

    private fun configureRunServer(
        project: Project,
        extension: PuppetExtension,
        runtime: Configuration,
        scenario: SourceSet,
        plan: ServerPlan,
    ) {
        project.tasks.withType(JavaExec::class.java).matching { it.name == RUN_SERVER }.configureEach { task ->
            task.classpath(
                folders(project, runtime, LibraryElements.CLASSES),
                folders(project, runtime, LibraryElements.RESOURCES),
            )
            // The scenarios aren't on the class path: Puppet loads them from their folders, and again when they change
            task.dependsOn(scenario.classesTaskName)
            val classes = scenario.output
            val sources = scenario.allSource.sourceDirectories
            val catalog = extension.catalog
            val parallel = extension.parallel
            val port = extension.port
            task.doFirst { (it as JavaExec).environment(PORT_VARIABLE, port.get()) }
            task.jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    buildList {
                        catalog.orNull?.let { add("-D$CATALOG_PROPERTY=$it") }
                        add("-D$CLASSES_PROPERTY=${classes.files.joinToString(File.pathSeparator)}")
                        add("-D$SOURCES_PROPERTY=${sources.files.joinToString(File.pathSeparator)}")
                        if (plan.headless.get()) {
                            add("-D$RUN_AND_EXIT_PROPERTY=true")
                            add("-D$PARALLEL_PROPERTY=${parallel.get()}")
                            plan.onlyFor.get()?.let { test ->
                                val patterns = testPatterns(test).joinToString(",") {
                                    URLEncoder.encode(it, StandardCharsets.UTF_8)
                                }
                                add("-D$RUN_ONLY_PROPERTY=$patterns")
                            }
                        }
                    }
                },
            )
        }
    }

    // A plugin's step that a Puppet step of the same name would silently replace is a compile error instead
    private fun failOnShadowedSteps(project: Project) {
        val compile = "compile${SCENARIO.replaceFirstChar(Char::uppercase)}Kotlin"
        project.pluginManager.withPlugin(KOTLIN_JVM) {
            project.tasks.withType(KotlinCompilationTask::class.java).matching { it.name == compile }.configureEach {
                it.compilerOptions.freeCompilerArgs.add("-Xwarning-level=EXTENSION_SHADOWED_BY_MEMBER:error")
            }
        }
    }

    // So IDEs offer to run scenario suites as tests
    private fun markScenariosAsTests(project: Project, scenario: SourceSet) {
        project.pluginManager.withPlugin("idea") {
            project.extensions.getByType(IdeaModel::class.java).module {
                it.testSources.from(scenario.allSource.sourceDirectories)
                it.testResources.from(scenario.resources.sourceDirectories)
            }
        }
    }

    private fun registerScenarioTest(
        project: Project,
        extension: PuppetExtension,
        scenario: SourceSet,
        main: SourceSet,
        group: String,
    ) {
        val engine = project.configurations.create("puppetJunit") { it.isCanBeConsumed = false }
        project.dependencies.addProvider(engine.name, extension.version.map { "$group:$ENGINE_NAME:$it" })
        project.dependencies.add(engine.name, "org.junit.platform:junit-platform-launcher:$JUNIT_PLATFORM")
        project.tasks.register(SCENARIO_TEST, Test::class.java) { task ->
            task.group = "verification"
            task.description = "Runs the scenarios as tests, on the dev server if one is up or else on a server " +
                "of its own that stops afterwards. Pick some with --tests."
            task.testClassesDirs = scenario.output.classesDirs
            // Gradle loads the suite classes to offer them to the engine, so they need what they're built on
            task.classpath = scenario.output + scenario.runtimeClasspath + main.output + main.compileClasspath + engine
            task.useJUnitPlatform { it.includeEngines("puppet") }
            val port = extension.port
            val parallel = extension.parallel
            task.jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    listOf("-Dpuppet.port=${port.get()}", "-Dpuppet.parallel=${parallel.get()}")
                },
            )
            task.outputs.upToDateWhen { false }
        }
    }

    // runScenarios and scenarioTest use the dev server if one is up, or else have runServer run the scenarios
    // headless and stop. scenarioTest then reports what that server wrote, and runs only the scenarios --tests picks.
    private fun registerRunScenarios(project: Project, extension: PuppetExtension, plan: ServerPlan) {
        val runServer = project.tasks.named(RUN_SERVER, JavaExec::class.java)
        val reports = project.layout.buildDirectory.dir("test-results/$RUN_SCENARIOS")
        val runScenarios = project.tasks.register(RUN_SCENARIOS) { task ->
            task.group = "verification"
            task.description = "Runs every scenario, on the dev server if one is up or else on a server of its own " +
                "that stops afterwards, and fails if any fails."
            task.dependsOn(runServer)
            task.outputs.upToDateWhen { false }
            task.doLast { runScenarios(it, runServer.get(), extension, plan.usedRunning.get(), reports.get().asFile) }
        }
        val scenarioTest = project.tasks.named(SCENARIO_TEST, Test::class.java)
        scenarioTest.configure { task ->
            task.dependsOn(runServer)
            task.jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    if (!plan.headless.get()) return@CommandLineArgumentProvider emptyList()
                    listOf("-D$OFFLINE_PROPERTY=${results(runServer.get().workingDir)}")
                },
            )
        }
        project.gradle.taskGraph.whenReady { graph ->
            val running = graph.hasTask(runScenarios.get())
            val testing = graph.hasTask(scenarioTest.get())
            if (!running && !testing) return@whenReady
            val port = extension.port.get()
            if (isListening(port)) {
                plan.usedRunning.set(true)
                runServer.configure { it.enabled = false }
                project.logger.lifecycle("Puppet: a dev server is answering on port $port, so the scenarios run there")
            } else {
                plan.headless.set(true)
                if (testing && !running) plan.onlyFor.set(scenarioTest.get())
                project.logger.lifecycle("Puppet: no dev server is up, so runServer runs the scenarios and stops")
                runServer.configure { task ->
                    task.doFirst {
                        results(task.workingDir).listFiles()?.filter { it.name.startsWith("latest.") }
                            ?.forEach(File::delete)
                    }
                }
            }
        }
    }

    // What --tests and the task's own filter ask for. Gradle keeps --tests apart from includeTestsMatching, behind a
    // method it doesn't publish, so it is read reflectively; if that fails, everything runs, which is only slower.
    private fun testPatterns(test: Test): List<String> {
        val filter = test.filter
        val fromCommandLine = runCatching {
            @Suppress("UNCHECKED_CAST")
            filter.javaClass.getMethod("getCommandLineIncludePatterns").invoke(filter) as Collection<String>
        }.getOrDefault(emptyList())
        return (fromCommandLine + filter.includePatterns).distinct()
    }

    private fun runScenarios(
        task: Task,
        runServer: JavaExec,
        extension: PuppetExtension,
        onRunning: Boolean,
        out: File,
    ) {
        val results = results(runServer.workingDir)
        if (onRunning) runOnServer(task, extension)
        val json = results.resolve("latest.json")
        if (!json.exists()) {
            throw GradleException("Puppet: the scenarios didn't run; there is no $json. See the server's log for why.")
        }
        results.resolve("latest.xml").takeIf { it.exists() }?.let { xml ->
            Files.createDirectories(out.toPath())
            xml.copyTo(out.resolve("TEST-PuppetScenarios.xml"), overwrite = true)
        }
        val report = json.readText()
        if (!report.startsWith("{\"passed\":true")) {
            val failed = Regex("\"passed\":false").findAll(report).count() - 1
            throw GradleException("Puppet: $failed scenarios failed. See ${results.resolve("failures")}")
        }
    }

    // The dev server is up, so run the scenarios there, after loading the ones just compiled
    private fun runOnServer(task: Task, extension: PuppetExtension) {
        val port = extension.port.get()
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()
        val post = { path: String ->
            http.send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        }
        post("/scenarios/reload")
        val reply = post("/scenarios/run?parallel=${extension.parallel.get()}")
        if (reply.statusCode() == STATUS_CONFLICT) throw GradleException("Puppet: ${reply.body().trim()}")
        task.logger.lifecycle(reply.body().trimEnd())
    }

    private fun results(workingDir: File) = workingDir.resolve("scenario-results")

    private fun isListening(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS) }
    }.isSuccess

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

    private fun ownCoordinates(): Properties {
        val resource = javaClass.getResourceAsStream("/puppet-gradle-plugin.properties")
            ?: error("The Puppet Gradle plugin doesn't know its version")
        return resource.use { Properties().apply { load(it) } }
    }

    /**
     * How runScenarios and scenarioTest get a server, decided once the task graph is known.
     */
    private class ServerPlan {
        // runServer runs the scenarios itself and stops
        val headless = AtomicBoolean()

        // A dev server was already up, so runServer doesn't run
        val usedRunning = AtomicBoolean()

        // The test task whose filter picks which scenarios a headless runServer runs; null runs them all
        val onlyFor = AtomicReference<Test?>()
    }

    private companion object {
        const val NAME = "puppet"
        const val ENGINE_NAME = "puppet-junit"
        const val JUNIT_PLATFORM = "1.11.4"
        const val SCENARIO = "scenario"
        const val SCENARIO_TEST = "scenarioTest"
        const val RUN_SCENARIOS = "runScenarios"
        const val RUN_SERVER = "runServer"
        const val HYTALE_TOOLS = "com.azuredoom.hytale-tools"
        const val KOTLIN_JVM = "org.jetbrains.kotlin.jvm"
        const val DEFAULT_PORT = 7790
        const val PORT_VARIABLE = "PUPPET_PORT"
        const val CONNECT_SECONDS = 5L
        const val CONNECT_TIMEOUT_MS = 1000
        const val STATUS_CONFLICT = 409

        // The Puppet plugin's system properties
        const val CATALOG_PROPERTY = "puppet.catalog"
        const val CLASSES_PROPERTY = "puppet.scenarioClasses"
        const val SOURCES_PROPERTY = "puppet.scenarioSources"
        const val RUN_AND_EXIT_PROPERTY = "puppet.runAndExit"
        const val PARALLEL_PROPERTY = "puppet.parallel"
        const val RUN_ONLY_PROPERTY = "puppet.runOnly"
        const val OFFLINE_PROPERTY = "puppet.offlineResults"
    }
}
