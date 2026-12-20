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
import java.util.concurrent.Executors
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
 * Runs scenarios one run at a time, each run in its own flat world that is removed afterwards. Results are also
 * written to `scenario-results/` in the server's folder, as JSON and JUnit XML.
 *
 * Scenarios come from every [ScenarioSuite] on the classpath, found through [ServiceLoader].
 */
class ScenarioRunner(private val puppets: Puppets) {

    private val byName: Map<String, Scenario> by lazy {
        ServiceLoader.load(ScenarioSuite::class.java, ScenarioSuite::class.java.classLoader)
            .flatMap { it.scenarios }
            .associateBy { it.name }
            .also { PuppetPlugin.LOGGER.atInfo().log("Found %d scenarios", it.size) }
    }
    private val lock = ReentrantLock()

    val names: List<String> get() = byName.keys.toList()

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
            return runInWorld(selected, parallel.coerceAtLeast(1), progress).also(::writeReports)
        } finally {
            lock.unlock()
        }
    }

    // A scenario that crashes fails and the run goes on
    @Suppress("DEPRECATION", "TooGenericExceptionCaught")
    private fun runInWorld(selected: List<Scenario>, parallel: Int, progress: (String) -> Unit): List<ScenarioResult> {
        val tag = (System.currentTimeMillis() % TAG_RANGE).toString(TAG_RADIX)
        val worldName = "puppet-scenarios-$tag"
        PuppetPlugin.LOGGER.atInfo().log("Running %d scenarios in world %s", selected.size, worldName)
        val world = Universe.get().addWorld(worldName, "Flat", null).get(WORLD_SECONDS, TimeUnit.SECONDS)
        val puppetIds = Collections.synchronizedList(mutableListOf<java.util.UUID>())
        val pool = Executors.newFixedThreadPool(parallel)
        val finished = AtomicInteger()
        try {
            return selected.mapIndexed { index, scenario -> pool.submit<ScenarioResult> {
                val origin = areaOrigin(index)
                // Each scenario gets its own tag, so puppets running side by side never share a name
                val context = PuppetScenarioContext(world, puppets, origin, tag + index.toString(TAG_RADIX))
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
                    context.cleanUp()
                    puppetIds += context.spawned.map { it.uuid }
                }
                ScenarioResult(scenario.name, passed, System.currentTimeMillis() - start, context.steps.toList())
                    .also {
                        val count = finished.incrementAndGet()
                        progress("[$count/${selected.size}] ${if (passed) "PASS" else "FAIL"} ${it.name}")
                    }
            } }.map { it.get() }
        } finally {
            pool.shutdownNow()
            val path = world.savePath
            runCatching { Universe.get().removeWorld(worldName) }
            runCatching { deleteRecursively(path) }
            forgetPlayers(puppetIds)
        }
    }

    // A grid of areas well inside the round world border (150 blocks in dev). An outsider starts 25 blocks east of
    // the block under test, out of every block's range and still inside the border.
    private fun areaOrigin(index: Int): Vector3i {
        val cell = index % (GRID * GRID)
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

    private companion object {
        const val SPACING = 50
        const val GRID = 4
        const val GRID_START = -75
        const val WORLD_SECONDS = 60L
        const val PLAYER_SAVE_MS = 1000L
        const val TAG_RANGE = 1_679_616L // 36^4: four base-36 characters
        const val TAG_RADIX = 36
    }
}
