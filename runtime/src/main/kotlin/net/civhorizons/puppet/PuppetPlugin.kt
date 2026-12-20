package net.civhorizons.puppet

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.HytaleServer
import com.hypixel.hytale.server.core.ShutdownReason
import com.hypixel.hytale.server.core.event.events.BootEvent
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import net.civhorizons.puppet.command.PuppetCommand
import net.civhorizons.puppet.command.ScenarioCommand
import net.civhorizons.puppet.http.ControlServer
import net.civhorizons.puppet.http.StreamFormat
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.scenario.RunListener
import net.civhorizons.puppet.scenario.ScenarioReports
import net.civhorizons.puppet.scenario.ScenarioResult
import net.civhorizons.puppet.scenario.ScenarioRunner
import net.civhorizons.puppet.scenario.ScenarioWatcher
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Tools for testing a plugin on a local dev server: puppet players driven by `/puppet` or by scenario tests,
 * `/scenarios` to run them, and a control endpoint on localhost for scripts. Never install it on a real server.
 *
 * It knows nothing of the plugin under test: scenarios come from the plugin's
 * [net.civhorizons.puppet.scenario.ScenarioCatalog].
 *
 * With the [RUN_AND_EXIT_PROPERTY] system property set to true, the server runs every scenario, or those
 * [RUN_ONLY_PROPERTY] picks, once it has booted, writes the results to `scenario-results/` and shuts down, as
 * `./gradlew runScenarios` and `scenarioTest` have it do when no dev server is running.
 */
class PuppetPlugin(init: JavaPluginInit) : JavaPlugin(init) {

    val puppets = Puppets()
    lateinit var scenarios: ScenarioRunner
        private set
    private lateinit var watcher: ScenarioWatcher

    private var control: ControlServer? = null

    init {
        instance = this
    }

    override fun setup() {
        LOGGER.atWarning().log("The Puppet plugin is loaded. They are for local development only.")
        puppets.register(eventRegistry)
        commandRegistry.registerCommand(PuppetCommand(puppets))
        scenarios = ScenarioRunner(puppets)
        watcher = ScenarioWatcher(scenarios)
        commandRegistry.registerCommand(ScenarioCommand(scenarios))
        if (System.getProperty(RUN_AND_EXIT_PROPERTY) == "true") {
            eventRegistry.registerGlobal(BootEvent::class.java) { runAndExit() }
        }
    }

    override fun start() {
        val port = System.getenv(PORT_VARIABLE)?.toIntOrNull() ?: DEFAULT_PORT
        control = ControlServer(port, puppets, scenarios, watcher).also { it.start() }
        watcher.start()
    }

    override fun shutdown() {
        watcher.stop()
        control?.stop()
        puppets.removeAll()
    }

    // Also writes the scenarios and each result in the control endpoint's line format, to latest.tsv and
    // latest.stream, so the JUnit engine can report a run it couldn't watch
    @Suppress("TooGenericExceptionCaught")
    private fun runAndExit() {
        Thread({
            try {
                val parallel = System.getProperty(PARALLEL_PROPERTY)?.toIntOrNull() ?: 1
                val only = System.getProperty(RUN_ONLY_PROPERTY).orEmpty().split(',')
                    .filter { it.isNotBlank() }.map { URLDecoder.decode(it, StandardCharsets.UTF_8) }
                val names = scenarios.selectByTestPatterns(only)
                LOGGER.atInfo().log("Running %d scenarios, then shutting down", names.size)
                val results = Path.of("scenario-results").also(Files::createDirectories)
                Files.writeString(results.resolve("latest.tsv"), StreamFormat.listing(scenarios))
                Files.newBufferedWriter(results.resolve("latest.stream")).use { out ->
                    val listener = object : RunListener {
                        override fun finished(result: ScenarioResult) {
                            synchronized(out) {
                                out.write(StreamFormat.finished(result, scenarios))
                                out.flush()
                            }
                        }
                    }
                    val report = ScenarioReports.text(scenarios.run(names, parallel, listener), scenarios)
                    report.lines().filter { it.isNotBlank() }.forEach { LOGGER.atInfo().log("%s", it) }
                }
            } catch (e: Exception) {
                LOGGER.atSevere().withCause(e).log("The scenarios couldn't run")
            } finally {
                HytaleServer.get().shutdownServer(ShutdownReason.SHUTDOWN)
            }
        }, "Puppet-RunAndExit").apply { isDaemon = true }.start()
    }

    companion object {
        val LOGGER: HytaleLogger = HytaleLogger.get("Puppet")

        const val PORT_VARIABLE = "PUPPET_PORT"
        const val DEFAULT_PORT = 7790

        /**
         * Set to true, the server runs every scenario after booting and then shuts down.
         */
        const val RUN_AND_EXIT_PROPERTY = "puppet.runAndExit"

        /**
         * Gradle test filter patterns, URL-encoded and separated by commas, that pick which scenarios a
         * [RUN_AND_EXIT_PROPERTY] run runs. Unset, it runs them all.
         */
        const val RUN_ONLY_PROPERTY = "puppet.runOnly"

        /**
         * How many scenarios run at once in a [RUN_AND_EXIT_PROPERTY] run.
         */
        const val PARALLEL_PROPERTY = "puppet.parallel"

        lateinit var instance: PuppetPlugin
            private set
    }
}
