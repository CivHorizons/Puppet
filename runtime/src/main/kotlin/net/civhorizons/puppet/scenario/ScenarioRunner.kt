package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.universe.Universe
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppets
import org.joml.Vector3i
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Comparator
import java.util.ServiceLoader
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * One scenario's outcome.
 */
data class ScenarioResult(val name: String, val passed: Boolean, val millis: Long, val steps: List<StepResult>) {
    val failure: StepResult? get() = steps.lastOrNull { it.failure != null }
}

/**
 * Where a scenario is in the current or last run, for the Scenarios page.
 */
class ScenarioProgress(val name: String, val suite: String) {
    enum class State { NOT_RUN, QUEUED, RUNNING, PASSED, FAILED, CANCELLED }

    @Volatile
    var state = State.NOT_RUN
        internal set

    // Set while it runs, so its steps can be read as they happen
    @Volatile
    internal var context: PuppetScenarioContext? = null

    @Volatile
    var result: ScenarioResult? = null
        internal set

    @Volatile
    var startedAt = 0L
        internal set

    /**
     * The steps so far, or of the last run.
     */
    val steps: List<StepResult> get() = context?.steps?.toList() ?: result?.steps.orEmpty()

    /**
     * The step running now, if it is running.
     */
    val currentStep: String? get() = context?.currentStep
}

/**
 * Runs scenarios one run at a time, each run in its own flat world that is removed afterwards. Results are also
 * written to `scenario-results/` in the server's folder, as JSON and JUnit XML.
 *
 * Scenarios come from every [ScenarioSuite] on the classpath, found through [ServiceLoader].
 */
class ScenarioRunner(private val puppets: Puppets) {

    private val suites: List<ScenarioSuite> by lazy {
        ServiceLoader.load(ScenarioSuite::class.java, ScenarioSuite::class.java.classLoader).toList()
    }

    private val byName: Map<String, Scenario> by lazy {
        suites.flatMap { it.scenarios }
            .associateBy { it.name }
            .also { PuppetPlugin.LOGGER.atInfo().log("Found %d scenarios", it.size) }
    }

    /**
     * Every scenario's progress, in suite order.
     */
    val progress: List<ScenarioProgress> by lazy {
        suites.flatMap { suite ->
            val suiteName = suite.javaClass.simpleName.removeSuffix("Scenarios").ifEmpty { suite.javaClass.simpleName }
            suite.scenarios.map { ScenarioProgress(it.name, suiteName) }
        }.distinctBy { it.name }
    }
    private val progressByName by lazy { progress.associateBy { it.name } }

    private val lock = ReentrantLock()

    @Volatile
    private var cancelled = false

    @Volatile
    private var running: List<Future<ScenarioResult>> = emptyList()

    val names: List<String> get() = byName.keys.toList()

    val isRunning: Boolean get() = lock.isLocked

    /**
     * Run the scenarios called [names], or all of them. Blocks until done; call it off the world threads.
     * [progress] hears a line as each scenario finishes. Up to [parallel] scenarios run at once, each in its own area.
     */
    fun run(
        names: List<String> = this.names,
        parallel: Int = 1,
        progress: (String) -> Unit = {},
    ): List<ScenarioResult> {
        val selected = names.map { byName[it] ?: throw IllegalArgumentException("No scenario called $it") }
        check(lock.tryLock()) { "Scenarios are already running" }
        try {
            cancelled = false
            selected.forEach { scenario ->
                progressByName[scenario.name]?.apply {
                    state = ScenarioProgress.State.QUEUED
                    result = null
                }
            }
            return runInWorld(selected, parallel.coerceIn(1, MAX_PARALLEL), progress).also(::writeReports)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Start running [names] on a thread of their own and return at once. [done] hears the results.
     *
     * @throws IllegalStateException if scenarios are already running
     */
    fun start(names: List<String>, parallel: Int = 1, done: (List<ScenarioResult>) -> Unit = {}) {
        check(!isRunning) { "Scenarios are already running" }
        names.forEach { require(it in byName) { "No scenario called $it" } }
        Thread({
            val results = runCatching { run(names, parallel) }
                .onFailure { PuppetPlugin.LOGGER.atWarning().withCause(it).log("Scenario run failed") }
                .getOrDefault(emptyList())
            done(results)
        }, "Puppet-Scenarios").apply { isDaemon = true }.start()
    }

    /**
     * Stop the current run: scenarios still waiting are skipped, and running ones are interrupted and cleaned up.
     */
    fun cancel() {
        if (!isRunning) return
        cancelled = true
        running.forEach { it.cancel(true) }
    }

    @Suppress("DEPRECATION")
    private fun runInWorld(selected: List<Scenario>, parallel: Int, progress: (String) -> Unit): List<ScenarioResult> {
        val tag = (System.currentTimeMillis() % TAG_RANGE).toString(TAG_RADIX)
        val worldName = "puppet-scenarios-$tag"
        PuppetPlugin.LOGGER.atInfo().log("Running %d scenarios in world %s", selected.size, worldName)
        val world = Universe.get().addWorld(worldName, "Flat", null).get(WORLD_SECONDS, TimeUnit.SECONDS)
        val puppetIds = Collections.synchronizedList(mutableListOf<java.util.UUID>())
        val pool = Executors.newFixedThreadPool(parallel)
        // Each running scenario borrows a free area, so no two scenarios ever share one
        val freeAreas = LinkedBlockingQueue((0 until MAX_PARALLEL).toList())
        val finished = AtomicInteger()
        try {
            val futures = selected.mapIndexed { index, scenario ->
                pool.submit<ScenarioResult> {
                    val area = freeAreas.take()
                    try {
                        val areaTag = tag + index.toString(TAG_RADIX)
                        val context = PuppetScenarioContext(world, puppets, areaOrigin(area), areaTag)
                        runOne(scenario, context, puppetIds).also {
                            val count = finished.incrementAndGet()
                            progress("[$count/${selected.size}] ${if (it.passed) "PASS" else "FAIL"} ${it.name}")
                        }
                    } finally {
                        freeAreas.put(area)
                    }
                }
            }
            running = futures
            return futures.mapIndexed { i, future ->
                try {
                    future.get()
                } catch (_: CancellationException) {
                    val name = selected[i].name
                    awaitSettled(name)
                    progressByName[name]?.result
                        ?: ScenarioResult(name, false, 0, listOf(StepResult("(cancelled)", 0, CANCELLED)))
                }
            }
        } finally {
            running = emptyList()
            pool.shutdownNow()
            pool.awaitTermination(WORLD_SECONDS, TimeUnit.SECONDS)
            this.progress.forEach { tracked ->
                if (tracked.state == ScenarioProgress.State.QUEUED || tracked.state == ScenarioProgress.State.RUNNING) {
                    tracked.state = ScenarioProgress.State.CANCELLED
                    tracked.context = null
                }
            }
            val path = world.savePath
            runCatching { Universe.get().removeWorld(worldName) }
            runCatching { deleteRecursively(path) }
            forgetPlayers(puppetIds)
        }
    }

    /**
     * Run [scenario] in [context], each scenario's own area and tag, so puppets running side by side never share a
     * name. A scenario that crashes fails and the run goes on.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun runOne(
        scenario: Scenario,
        context: PuppetScenarioContext,
        puppetIds: MutableList<java.util.UUID>,
    ): ScenarioResult {
        val tracked = progressByName[scenario.name]
        if (cancelled) {
            tracked?.state = ScenarioProgress.State.CANCELLED
            return ScenarioResult(scenario.name, false, 0, listOf(StepResult("(cancelled)", 0, CANCELLED)))
        }
        tracked?.apply {
            this.context = context
            startedAt = System.currentTimeMillis()
            state = ScenarioProgress.State.RUNNING
        }
        val start = System.currentTimeMillis()
        val passed = try {
            scenario.body(context)
            true
        } catch (e: ScenarioFailed) {
            PuppetPlugin.LOGGER.atWarning().log("Scenario '%s' failed at %s", scenario.name, e.message)
            false
        } catch (e: Exception) {
            context.steps += StepResult("(scenario)", 0, e.toString())
            false
        } finally {
            // An interrupted scenario still cleans up after itself
            Thread.interrupted()
            context.cleanUp()
            puppetIds += context.spawned.map { it.uuid }
        }
        val result = ScenarioResult(scenario.name, passed, System.currentTimeMillis() - start, context.steps.toList())
        tracked?.apply {
            this.result = result
            state = when {
                passed -> ScenarioProgress.State.PASSED
                cancelled -> ScenarioProgress.State.CANCELLED
                else -> ScenarioProgress.State.FAILED
            }
            this.context = null
        }
        return result
    }

    // A cancelled future returns at once, while its scenario may still be cleaning up
    private fun awaitSettled(name: String) {
        val tracked = progressByName[name] ?: return
        val deadline = System.currentTimeMillis() + SETTLE_MS
        while (tracked.state == ScenarioProgress.State.RUNNING && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MS)
        }
    }

    // One of a grid of areas well inside the round world border (150 blocks in dev). An outsider starts 25 blocks east
    // of the block under test, out of every block's range and still inside the border.
    private fun areaOrigin(cell: Int): Vector3i {
        return Vector3i(GRID_START + cell % GRID * SPACING, 0, GRID_START + cell / GRID * SPACING)
    }

    // Each scenario puppet is a new player, whose data the server saves when it leaves. Saving happens in the
    // background, so wait a moment before removing it.
    private fun forgetPlayers(ids: List<java.util.UUID>) {
        Thread.sleep(PLAYER_SAVE_MS)
        ids.forEach { id ->
            listOf("$id.json", "$id.json.bak").forEach { file ->
                runCatching { Files.deleteIfExists(Path.of("universe", "players", file)) }
            }
        }
    }

    private fun writeReports(results: List<ScenarioResult>) {
        runCatching {
            val dir = Path.of("scenario-results").also(Files::createDirectories)
            Files.writeString(dir.resolve("latest.json"), ScenarioReports.json(results))
            Files.writeString(dir.resolve("latest.xml"), ScenarioReports.junit(results))
        }.onFailure { PuppetPlugin.LOGGER.atWarning().withCause(it).log("Couldn't write scenario results") }
    }

    private fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    companion object {
        /**
         * The most scenarios that run at once: one per area.
         */
        const val MAX_PARALLEL = 16

        private const val SPACING = 50
        private const val GRID = 4 // GRID by GRID areas: MAX_PARALLEL of them
        private const val GRID_START = -75
        private const val WORLD_SECONDS = 60L
        private const val PLAYER_SAVE_MS = 1000L
        private const val TAG_RANGE = 1_679_616L // 36^4: four base-36 characters
        private const val TAG_RADIX = 36
        private const val SETTLE_MS = 30_000L
        private const val POLL_MS = 100L
        private const val CANCELLED = "Cancelled"
    }
}
