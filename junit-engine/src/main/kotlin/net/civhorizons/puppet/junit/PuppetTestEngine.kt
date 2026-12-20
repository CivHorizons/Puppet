package net.civhorizons.puppet.junit

import org.junit.platform.engine.EngineDiscoveryRequest
import org.junit.platform.engine.ExecutionRequest
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestEngine
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.discovery.ClassSelector
import org.junit.platform.engine.discovery.ClasspathRootSelector
import org.junit.platform.engine.discovery.MethodSelector
import org.junit.platform.engine.discovery.PackageSelector
import org.junit.platform.engine.discovery.UniqueIdSelector
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.EngineDescriptor
import org.junit.platform.engine.support.descriptor.MethodSource
import java.io.File

/**
 * Runs Puppet scenarios as tests, on the dev server that is running, through its control endpoint. Each suite is a
 * test class and each scenario a test in it, so Gradle reports them and IDEs show, filter and rerun them.
 *
 * Settings, as JUnit configuration parameters or system properties:
 * - `puppet.port`: the control endpoint's port, 7790 by default
 * - `puppet.parallel`: how many scenarios run at once, 1 by default
 * - `puppet.offlineResults`: a `scenario-results` folder that a server which has since stopped wrote `latest.tsv`
 *   and `latest.stream` to. Set, the engine reports that run instead of asking a server. The Gradle plugin sets it
 *   when no dev server is up, after `runServer` ran the scenarios on its own.
 */
class PuppetTestEngine : TestEngine {

    override fun getId() = ENGINE_ID

    override fun discover(request: EngineDiscoveryRequest, uniqueId: UniqueId): TestDescriptor {
        val engine = EngineDescriptor(uniqueId, "Puppet scenarios")
        val wanted = Wanted.from(request)
        // Anything else that runs JUnit, such as unit tests, mustn't need a server
        if (wanted.isEmpty) return engine

        val parameters = request.configurationParameters
        val listing = when (val offline = parameters.get(OFFLINE).orElse(null)) {
            null -> PuppetClient(port(parameters.get(PORT).orElse(null))).run {
                reload()
                list()
            }
            else -> parseListing(offlineFile(offline, LISTING).readText())
        }
        listing.filter(wanted::matches).groupBy { it.suiteClass }.forEach { (suiteClass, scenarios) ->
            val suite = SuiteDescriptor(uniqueId.append(SUITE, suiteClass), scenarios.first().suite, suiteClass)
            scenarios.forEach { scenario ->
                suite.addChild(ScenarioDescriptor(suite.uniqueId.append(SCENARIO, scenario.name), scenario))
            }
            engine.addChild(suite)
        }
        return engine
    }

    override fun execute(request: ExecutionRequest) {
        val root = request.rootTestDescriptor
        val listener = request.engineExecutionListener
        val parameters = request.configurationParameters
        listener.executionStarted(root)
        val offline = parameters.get(OFFLINE).orElse(null)
        val source: ScenarioSource = if (offline != null) {
            OfflineSource(offlineFile(offline, RESULTS))
        } else {
            LiveSource(
                PuppetClient(port(parameters.get(PORT).orElse(null))),
                parameters.get(PARALLEL).orElse(null)?.toIntOrNull() ?: 1,
            )
        }
        val result = runCatching { ScenarioExecution(root, listener, source).run() }
        listener.executionFinished(
            root,
            result.fold({ TestExecutionResult.successful() }, { TestExecutionResult.failed(it) }),
        )
    }

    private fun offlineFile(folder: String, name: String): File = File(folder, name).also {
        if (!it.exists()) {
            throw PuppetServerException(
                "The server that was started for the scenarios didn't write $it. See its log above for why.",
            )
        }
    }

    private fun port(value: String?) =
        value?.toIntOrNull() ?: System.getenv("PUPPET_PORT")?.toIntOrNull() ?: DEFAULT_PORT

    /**
     * What a discovery request asks for, among the scenarios the server lists.
     */
    private class Wanted(
        val classes: Set<String>,
        val methods: Set<Pair<String, String>>,
        val ids: List<UniqueId>,
        val everything: Boolean,
    ) {
        val isEmpty get() = classes.isEmpty() && methods.isEmpty() && ids.isEmpty() && !everything

        fun matches(scenario: ListedScenario): Boolean =
            everything ||
                scenario.suiteClass in classes ||
                (scenario.suiteClass to scenario.name) in methods ||
                ids.any { id -> id.segments.size == 1 || id.picks(scenario) }

        private fun UniqueId.picks(scenario: ListedScenario) =
            segments.any { it.type == SUITE && it.value == scenario.suiteClass } &&
                segments.none { it.type == SCENARIO && it.value != scenario.name }

        companion object {
            fun from(request: EngineDiscoveryRequest) = Wanted(
                request.getSelectorsByType(ClassSelector::class.java).map { it.className }.toSet(),
                request.getSelectorsByType(MethodSelector::class.java).map { it.className to it.methodName }.toSet(),
                request.getSelectorsByType(UniqueIdSelector::class.java).map { it.uniqueId }
                    .filter { it.engineId.orElse(null) == ENGINE_ID },
                request.getSelectorsByType(ClasspathRootSelector::class.java).isNotEmpty() ||
                    request.getSelectorsByType(PackageSelector::class.java).isNotEmpty(),
            )
        }
    }

    internal companion object {
        const val ENGINE_ID = "puppet"
        const val SUITE = "suite"
        const val SCENARIO = "scenario"
        const val PORT = "puppet.port"
        const val PARALLEL = "puppet.parallel"
        const val OFFLINE = "puppet.offlineResults"
        const val LISTING = "latest.tsv"
        const val RESULTS = "latest.stream"
        const val DEFAULT_PORT = 7790
    }
}

/**
 * A scenario suite, shown as its class.
 */
internal class SuiteDescriptor(id: UniqueId, name: String, val suiteClass: String) :
    AbstractTestDescriptor(id, name, ClassSource.from(suiteClass)) {
    override fun getType() = TestDescriptor.Type.CONTAINER
}

/**
 * A scenario, shown as a test of its suite named after it.
 */
internal class ScenarioDescriptor(id: UniqueId, val scenario: ListedScenario) :
    AbstractTestDescriptor(id, scenario.name, MethodSource.from(scenario.suiteClass, scenario.name)) {
    override fun getType() = TestDescriptor.Type.TEST
}
