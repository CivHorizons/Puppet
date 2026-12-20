package net.civhorizons.puppet.junit

import org.junit.platform.engine.EngineExecutionListener
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestExecutionResult
import java.io.File

/**
 * Where a run's results come from: lines in the control endpoint's stream format, handed to `onLine` split into
 * fields.
 */
internal fun interface ScenarioSource {
    fun run(names: List<String>, onLine: (List<String>) -> Unit)
}

/**
 * Runs the scenarios on the dev server now. Stopping the test run, which ends this JVM, stops them on the server too.
 */
internal class LiveSource(private val client: PuppetClient, private val parallel: Int) : ScenarioSource {
    override fun run(names: List<String>, onLine: (List<String>) -> Unit) {
        val stopOnExit = Thread({ client.cancel() }, "Puppet-Cancel")
        Runtime.getRuntime().addShutdownHook(stopOnExit)
        try {
            client.run(names, parallel, onLine)
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(stopOnExit) }
        }
    }
}

/**
 * Reads the results a server that has since stopped wrote to [file].
 */
internal class OfflineSource(private val file: File) : ScenarioSource {
    override fun run(names: List<String>, onLine: (List<String>) -> Unit) =
        file.readLines().filter { it.isNotBlank() }.forEach { onLine(Fields.split(it)) }
}

/**
 * One run of the discovered scenarios, reported to JUnit as each starts and finishes.
 */
internal class ScenarioExecution(
    private val root: TestDescriptor,
    private val listener: EngineExecutionListener,
    private val source: ScenarioSource,
) {
    private val scenarios = root.descendants.filterIsInstance<ScenarioDescriptor>()
    private val byName = scenarios.associateBy { it.scenario.name }
    private val started = HashSet<TestDescriptor>()
    private val finished = HashSet<TestDescriptor>()

    fun run() {
        if (scenarios.isEmpty()) return
        var error: Throwable? = null
        try {
            source.run(scenarios.map { it.scenario.name }, ::onLine)
        } catch (e: PuppetServerException) {
            error = e
        }
        // Whatever the server didn't report fails, with the reason if there was one
        val missing = error ?: IllegalStateException("The server ended the run before this scenario finished")
        scenarios.filter { it !in finished }.forEach { finish(it, TestExecutionResult.failed(missing)) }
    }

    private fun onLine(fields: List<String>) {
        when (fields.firstOrNull()) {
            "started" -> byName[fields.getOrNull(1)]?.let(::start)
            "finished" -> byName[fields.getOrNull(1)]?.let { finish(it, result(it, fields)) }
            "error" -> throw PuppetServerException("The dev server couldn't run the scenarios: ${fields.getOrNull(1)}")
        }
    }

    private fun result(descriptor: ScenarioDescriptor, fields: List<String>): TestExecutionResult {
        if (fields.getOrNull(2) == "PASS") return TestExecutionResult.successful()
        val step = fields.getOrNull(STEP).orEmpty().ifEmpty { "The scenario failed" }
        val details = fields.getOrNull(DETAILS).orEmpty()
        val line = fields.getOrNull(LINE)?.toIntOrNull() ?: descriptor.scenario.line
        return TestExecutionResult.failed(ScenarioFailure(step, details, descriptor.scenario, line))
    }

    private fun start(descriptor: TestDescriptor) {
        if (!started.add(descriptor)) return
        descriptor.parent.filter { it != root }.ifPresent(::start)
        listener.executionStarted(descriptor)
    }

    private fun finish(descriptor: TestDescriptor, result: TestExecutionResult) {
        if (descriptor in finished) return
        start(descriptor)
        finished += descriptor
        listener.executionFinished(descriptor, result)
        // A suite finishes with its last scenario
        val suite = descriptor.parent.orElse(null)?.takeIf { it != root } ?: return
        if (suite.children.all { it in finished }) {
            finished += suite
            listener.executionFinished(suite, TestExecutionResult.successful())
        }
    }

    private companion object {
        const val STEP = 4
        const val DETAILS = 5
        const val LINE = 6
    }
}

/**
 * A failed scenario. Its stack is the one line of the suite where it failed, so IDEs link straight to it.
 */
class ScenarioFailure internal constructor(step: String, details: String, scenario: ListedScenario, line: Int?) :
    AssertionError(if (details.isEmpty()) step else "$step\n\n$details") {

    init {
        stackTrace = arrayOf(StackTraceElement(scenario.suiteClass, "scenario", scenario.fileName, line ?: -1))
    }
}
