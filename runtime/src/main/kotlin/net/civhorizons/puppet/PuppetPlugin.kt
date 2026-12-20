package net.civhorizons.puppet

import com.hypixel.hytale.logger.HytaleLogger
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import net.civhorizons.puppet.command.PuppetCommand
import net.civhorizons.puppet.command.ScenarioCommand
import net.civhorizons.puppet.http.ControlServer
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.scenario.ScenarioRunner

/**
 * Tools for testing a plugin on a local dev server: puppet players driven by `/puppet` or by scenario tests,
 * `/scenarios` to run them, and a control endpoint on localhost for scripts. Never install it on a real server.
 *
 * It knows nothing of the plugin under test: scenarios come from [net.civhorizons.puppet.scenario.ScenarioSuite]s
 * on the classpath.
 */
class PuppetPlugin(init: JavaPluginInit) : JavaPlugin(init) {

    val puppets = Puppets()
    lateinit var scenarios: ScenarioRunner
        private set

    private var control: ControlServer? = null

    init {
        instance = this
    }

    override fun setup() {
        LOGGER.atWarning().log("The Puppet plugin is loaded. They are for local development only.")
        puppets.register(eventRegistry)
        commandRegistry.registerCommand(PuppetCommand(puppets))
        scenarios = ScenarioRunner(puppets)
        commandRegistry.registerCommand(ScenarioCommand(scenarios))
    }

    override fun start() {
        val port = System.getenv(PORT_VARIABLE)?.toIntOrNull() ?: DEFAULT_PORT
        control = ControlServer(port, puppets, scenarios).also { it.start() }
    }

    override fun shutdown() {
        control?.stop()
        puppets.removeAll()
    }

    companion object {
        val LOGGER: HytaleLogger = HytaleLogger.get("Puppet")

        const val PORT_VARIABLE = "PUPPET_PORT"
        const val DEFAULT_PORT = 7790

        lateinit var instance: PuppetPlugin
            private set
    }
}
