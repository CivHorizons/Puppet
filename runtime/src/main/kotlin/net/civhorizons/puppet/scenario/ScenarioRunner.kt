package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.universe.Universe
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppets
import org.joml.Vector3i
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo

/**
 * One scenario's outcome.
 *
 * @param snapshot what the scenario left behind when it failed, see [PuppetScenarioContext.snapshot]
 */
data class ScenarioResult(
    val name: String,
    val passed: Boolean,
    val millis: Long,
    val steps: List<StepResult>,
    val suite: String = "",
    val source: SourceLocation? = null,
    val snapshot: String? = null,
) {
    val failure: StepResult? get() = steps.lastOrNull { it.failure != null }
}

/**
 * Hears about a run as it happens. Called on the runner's threads.
 */
interface RunListener {
    fun started(name: String) {}

    fun finished(result: ScenarioResult) {}
}

/**
 * Where a scenario is in the current or last run, for the Scenarios page.
 */
class ScenarioProgress(val name: String, val suite: String, val suiteClass: String, val source: SourceLocation?) {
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
 * A suite as registered, with the name it is shown under.
 */
class LoadedSuite(val name: String, val className: String, val scenarios: List<LoadedScenario>)

/**
 * What [ScenarioRunner.reload] changed: the suites whose classes changed, or every suite when something they share
 * did.
 */
class Reload(val suites: List<String>, val everything: Boolean, val scenarios: Int)

/**
 * Runs scenarios one run at a time, each run in its own flat world that is removed afterwards. Results are also
 * written to `scenario-results/` in the server's folder, as JSON and JUnit XML, with a file per failure.
 *
 * Scenarios come from the suites registered by the [ScenarioCatalog] named in the [CATALOG_PROPERTY] system
 * property. When [CLASSES_PROPERTY] names the folders the scenarios are compiled to, they load in a class loader of
 * their own, and [reload] loads them again after they are recompiled, without restarting the server.
 */
@Suppress("TooManyFunctions")
class ScenarioRunner(private val puppets: Puppets) {

    private val classDirs: List<Path> = paths(CLASSES_PROPERTY)
    private val sourceRoots: List<Path> = paths(SOURCES_PROPERTY)

    /**
     * Whether [reload] can pick up recompiled scenarios.
     */
    val reloadable: Boolean get() = classDirs.isNotEmpty()

    private class Loaded(
        val catalog: ScenarioCatalog?,
        val suites: List<LoadedSuite>,
        val loader: URLClassLoader?,
        val classHashes: Map<String, Long>,
        val progress: List<ScenarioProgress>,
    ) {
        val byName: Map<String, LoadedScenario> = suites.flatMap { it.scenarios }.associateBy { it.name }
        val progressByName: Map<String, ScenarioProgress> = progress.associateBy { it.name }
    }

    private val loadLock = Any()

    @Volatile
    private var current: Loaded? = null

    private val loaded: Loaded
        get() = current ?: synchronized(loadLock) { current ?: load(null).also { current = it } }

    /**
     * Goes up by one each time the scenarios are loaded again.
     */
    @Volatile
    var generation = 0
        private set

    private val lock = ReentrantLock()

    @Volatile
    private var cancelled = false

    @Volatile
    private var running: List<Future<ScenarioResult>> = emptyList()

    val names: List<String> get() = loaded.byName.keys.toList()

    val suites: List<LoadedSuite> get() = loaded.suites

    /**
     * Every scenario's progress, in suite order.
     */
    val progress: List<ScenarioProgress> get() = loaded.progress

    val isRunning: Boolean get() = lock.isLocked

    /**
     * Load the scenarios again from their class folders, keeping each one's last result.
     *
     * @throws IllegalStateException if scenarios are running, or they can't be reloaded
     */
    fun reload(): Reload {
        check(reloadable) {
            "Scenarios load with the server, so only a restart picks up changes. Set $CLASSES_PROPERTY."
        }
        check(lock.tryLock()) { "Scenarios are running; reload once they finish" }
        try {
            val previous = loaded
            val next = synchronized(loadLock) { load(previous).also { current = it } }
            generation++
            runCatching { previous.loader?.close() }
            val changed = changedSuites(previous, next)
            PuppetPlugin.LOGGER.atInfo().log("Reloaded %d scenarios", next.byName.size)
            return changed
        } finally {
            lock.unlock()
        }
    }

    /**
     * The names of the scenarios that match: in the suite called [suite] (its shown name or class name), whose name
     * matches [match] (a glob with `*` and `?`, or else any part of the name, ignoring case), and that failed in the
     * last run if [failedOnly]. A missing filter matches everything.
     */
    fun select(suite: String? = null, match: String? = null, failedOnly: Boolean = false): List<String> {
        val nameMatches = match?.let(::nameMatcher)
        return progress.filter { scenario ->
            (suite == null || suiteMatches(scenario, suite)) &&
                (nameMatches == null || nameMatches(scenario.name)) &&
                (!failedOnly || scenario.state == ScenarioProgress.State.FAILED)
        }.map { it.name }
    }

    /**
     * The names of the scenarios that Gradle test filters such as `--tests '*SentryAlertScenarios'` or
     * `--tests 'net.example.HelloScenarios.hello on its own*'` pick. A pattern matches a suite class, by its full or
     * simple name, or a scenario as `<suite class>.<scenario name>`, with `*` matching anything. If nothing matches,
     * which a pattern Gradle reads differently could cause, every scenario is picked: running too many is safe, as the
     * test filter still decides which are reported.
     */
    fun selectByTestPatterns(patterns: List<String>): List<String> {
        if (patterns.isEmpty()) return names
        val regexes = patterns.map { pattern ->
            pattern.split('*').joinToString(".*") { Regex.escape(it) }.toRegex()
        }
        val picked = progress.filter { scenario ->
            val simple = scenario.suiteClass.substringAfterLast('.')
            val candidates = listOf(
                scenario.suiteClass, simple, "${scenario.suiteClass}.${scenario.name}", "$simple.${scenario.name}",
            )
            regexes.any { regex -> candidates.any(regex::matches) }
        }.map { it.name }
        return picked.ifEmpty { names }
    }

    /**
     * The source file the scenario or step at [location] is in, if it can be found among the [SOURCES_PROPERTY]
     * folders.
     */
    fun sourceFile(location: SourceLocation): Path? {
        val fileName = location.fileName ?: return null
        val folder = location.className.substringBeforeLast('.', "").replace('.', File.separatorChar)
        return sourceRoots.map { it.resolve(folder).resolve(fileName) }.firstOrNull(Files::exists)
    }

    /**
     * Run the scenarios called [names], or all of them. Blocks until done; call it off the world threads.
     * [listener] hears as each scenario starts and finishes. Up to [parallel] scenarios run at once, each in its own
     * area.
     */
    fun run(
        names: List<String> = this.names,
        parallel: Int = 1,
        listener: RunListener = object : RunListener {},
    ): List<ScenarioResult> {
        check(lock.tryLock()) { "Scenarios are already running" }
        try {
            val state = loaded
            val selected = names.map { state.byName[it] ?: throw IllegalArgumentException("No scenario called $it") }
            cancelled = false
            selected.forEach { scenario ->
                state.progressByName[scenario.name]?.apply {
                    this.state = ScenarioProgress.State.QUEUED
                    result = null
                }
            }
            hook(state) { beforeRun() }
            val results = runInWorld(state, selected, parallel.coerceIn(1, MAX_PARALLEL), listener)
            hook(state) { afterRun(results) }
            writeReports(results)
            return results
        } finally {
            lock.unlock()
        }
    }

    /**
     * Run [names] [times] times over, one run after another, to catch scenarios that only fail sometimes. Stops early
     * if the run is cancelled.
     *
     * @return each run's results
     */
    fun runRepeatedly(
        names: List<String>,
        parallel: Int,
        times: Int,
        listener: RunListener = object : RunListener {},
    ): List<List<ScenarioResult>> = buildList {
        repeat(times.coerceAtLeast(1)) {
            if (cancelled && isNotEmpty()) return@buildList
            add(run(names, parallel, listener))
        }
    }

    /**
     * Start running [names] on a thread of their own and return at once. [done] hears the results.
     *
     * @throws IllegalStateException if scenarios are already running
     */
    fun start(names: List<String>, parallel: Int = 1, done: (List<ScenarioResult>) -> Unit = {}) {
        check(!isRunning) { "Scenarios are already running" }
        names.forEach { require(it in loaded.byName) { "No scenario called $it" } }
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

    // --- Loading ---

    private fun load(previous: Loaded?): Loaded {
        val catalogName = System.getProperty(CATALOG_PROPERTY)
        if (catalogName == null) {
            PuppetPlugin.LOGGER.atWarning().log("%s isn't set, so there are no scenarios", CATALOG_PROPERTY)
            return Loaded(null, emptyList(), null, emptyMap(), emptyList())
        }
        val parent = ScenarioCatalog::class.java.classLoader
        val loader = classDirs.takeIf { it.isNotEmpty() }?.let { dirs ->
            URLClassLoader("puppet-scenarios", dirs.map { it.toUri().toURL() }.toTypedArray(), parent)
        }
        val catalog = Class.forName(catalogName, true, loader ?: parent)
            .getDeclaredConstructor()
            .newInstance() as? ScenarioCatalog
            ?: error("$CATALOG_PROPERTY names $catalogName, which isn't a ScenarioCatalog")
        val registered = buildList { catalog.register { add(it) } }
        val suites = registered.map { suite ->
            val type = suite.javaClass
            val name = type.simpleName.removeSuffix("Scenarios").ifEmpty { type.simpleName }
            LoadedSuite(name, type.name, loadScenarios(suite))
        }
        warnAboutDuplicates(suites)
        val progress = suites.flatMap { suite ->
            suite.scenarios.map { ScenarioProgress(it.name, suite.name, suite.className, it.source) }
        }.distinctBy { it.name }
        previous?.progressByName?.let { before ->
            progress.forEach { now ->
                before[now.name]?.takeIf { it.state in SETTLED_STATES }?.let { was ->
                    now.state = was.state
                    now.result = was.result
                }
            }
        }
        return Loaded(catalog, suites, loader, hashClasses(), progress)
    }

    private fun warnAboutDuplicates(suites: List<LoadedSuite>) {
        suites.flatMap { it.scenarios }.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
            PuppetPlugin.LOGGER.atWarning().log("More than one scenario is called '%s'; only the first runs", it)
        }
    }

    // Each compiled class's checksum, by class name
    private fun hashClasses(): Map<String, Long> = classDirs.flatMap { dir ->
        if (!Files.isDirectory(dir)) return@flatMap emptyList()
        Files.walk(dir).use { paths ->
            paths.filter { it.isRegularFile() && it.extension == "class" }.map { file ->
                val name = file.relativeTo(dir).toString().removeSuffix(".class").replace(File.separatorChar, '.')
                name to CRC32().apply { update(file.readBytes()) }.value
            }.toList()
        }
    }.toMap()

    private fun changedSuites(before: Loaded, after: Loaded): Reload {
        val changed = (before.classHashes.keys + after.classHashes.keys)
            .filter { before.classHashes[it] != after.classHashes[it] }
        val suiteClasses = after.suites.map { it.className }
        val owner = { name: String -> suiteClasses.firstOrNull { name == it || name.startsWith("$it$") } }
        val everything = changed.any { owner(it) == null }
        val suites = if (everything) after.suites.map { it.name } else {
            changed.mapNotNull(owner).distinct().mapNotNull { className ->
                after.suites.firstOrNull { it.className == className }?.name
            }
        }
        if (changed.isEmpty()) return Reload(emptyList(), false, after.byName.size)
        return Reload(suites, everything, after.byName.size)
    }

    private fun suiteMatches(scenario: ScenarioProgress, suite: String) =
        scenario.suite.equals(suite, ignoreCase = true) ||
            scenario.suiteClass.equals(suite, ignoreCase = true) ||
            scenario.suiteClass.substringAfterLast('.').equals(suite, ignoreCase = true)

    private fun nameMatcher(pattern: String): (String) -> Boolean {
        if ('*' !in pattern && '?' !in pattern) return { it.contains(pattern, ignoreCase = true) }
        val regex = pattern.split('*').joinToString(".*") { part ->
            part.split('?').joinToString(".") { Regex.escape(it) }
        }.toRegex(RegexOption.IGNORE_CASE)
        return { regex.matches(it) }
    }

    // --- Running ---

    @Suppress("DEPRECATION", "LongMethod")
    private fun runInWorld(
        state: Loaded,
        selected: List<LoadedScenario>,
        parallel: Int,
        listener: RunListener,
    ): List<ScenarioResult> {
        val tag = (System.currentTimeMillis() % TAG_RANGE).toString(TAG_RADIX)
        val worldName = "puppet-scenarios-$tag"
        PuppetPlugin.LOGGER.atInfo().log("Running %d scenarios in world %s", selected.size, worldName)
        val world = addScenarioWorld(worldName)
        val puppetIds = Collections.synchronizedList(mutableListOf<UUID>())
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
                        val suiteClass = state.progressByName[scenario.name]?.suiteClass
                        val ownWorld = if (scenario.ownWorld) "$worldName-$areaTag" else null
                        val scenarioWorld = ownWorld?.let(::addScenarioWorld) ?: world
                        try {
                            val context = PuppetScenarioContext(
                                scenarioWorld, puppets, areaOrigin(area), areaTag, suiteClass, ownWorld != null,
                            )
                            runOne(state, scenario, context, puppetIds, listener).also {
                                val count = finished.incrementAndGet()
                                PuppetPlugin.LOGGER.atInfo().log(
                                    "[%d/%d] %s %s", count, selected.size, if (it.passed) "PASS" else "FAIL", it.name,
                                )
                            }
                        } finally {
                            if (ownWorld != null) runCatching { removeScenarioWorld(ownWorld, scenarioWorld) }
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
                    awaitSettled(state, name)
                    (state.progressByName[name]?.result ?: cancelledResult(state, selected[i]))
                        .also(listener::finished)
                }
            }
        } finally {
            running = emptyList()
            pool.shutdownNow()
            pool.awaitTermination(WORLD_SECONDS, TimeUnit.SECONDS)
            state.progress.forEach { tracked ->
                if (tracked.state == ScenarioProgress.State.QUEUED || tracked.state == ScenarioProgress.State.RUNNING) {
                    tracked.state = ScenarioProgress.State.CANCELLED
                    tracked.context = null
                }
            }
            runCatching { removeScenarioWorld(worldName, world) }
            forgetPlayers(puppetIds)
        }
    }

    /**
     * Run [scenario] in [context], each scenario's own area and tag, so puppets running side by side never share a
     * name. A scenario that crashes fails and the run goes on.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun runOne(
        state: Loaded,
        scenario: LoadedScenario,
        context: PuppetScenarioContext,
        puppetIds: MutableList<UUID>,
        listener: RunListener,
    ): ScenarioResult {
        val tracked = state.progressByName[scenario.name]
        if (cancelled) {
            tracked?.state = ScenarioProgress.State.CANCELLED
            return cancelledResult(state, scenario).also(listener::finished)
        }
        tracked?.apply {
            this.context = context
            startedAt = System.currentTimeMillis()
            this.state = ScenarioProgress.State.RUNNING
        }
        listener.started(scenario.name)
        val start = System.currentTimeMillis()
        var snapshot: String? = null
        val passed = try {
            context.snapshotGround()
            scenario.body(context)
            true
        } catch (e: ScenarioFailed) {
            PuppetPlugin.LOGGER.atWarning().log("Scenario '%s' failed at %s", scenario.name, e.message)
            false
        } catch (e: Exception) {
            val line = tracked?.suiteClass?.let { lineIn(it, e) }
            context.steps += StepResult("(scenario)", 0, e.toString(), line)
            false
        } finally {
            // An interrupted scenario still cleans up after itself
            val interrupted = Thread.interrupted()
            if (!interrupted && !cancelled && context.steps.any { it.failure != null }) {
                snapshot = runCatching { context.snapshot() }.getOrNull()
            }
            context.cleanUp()
            puppetIds += context.actors.map { it.uuid }
        }
        val result = ScenarioResult(
            scenario.name, passed, System.currentTimeMillis() - start, context.steps.toList(),
            tracked?.suite.orEmpty(), scenario.source, snapshot,
        )
        tracked?.apply {
            this.result = result
            this.state = when {
                passed -> ScenarioProgress.State.PASSED
                cancelled -> ScenarioProgress.State.CANCELLED
                else -> ScenarioProgress.State.FAILED
            }
            this.context = null
        }
        hook(state) { afterScenario(result) }
        listener.finished(result)
        return result
    }

    private fun cancelledResult(state: Loaded, scenario: LoadedScenario) = ScenarioResult(
        scenario.name, false, 0, listOf(StepResult("(cancelled)", 0, CANCELLED)),
        state.progressByName[scenario.name]?.suite.orEmpty(), scenario.source,
    )

    @Suppress("TooGenericExceptionCaught")
    private fun hook(state: Loaded, block: ScenarioCatalog.() -> Unit) {
        val catalog = state.catalog ?: return
        try {
            catalog.block()
        } catch (e: Exception) {
            PuppetPlugin.LOGGER.atWarning().withCause(e).log("A scenario catalog hook failed")
        }
    }

    // A cancelled future returns at once, while its scenario may still be cleaning up
    private fun awaitSettled(state: Loaded, name: String) {
        val tracked = state.progressByName[name] ?: return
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
    private fun forgetPlayers(ids: List<UUID>) {
        Thread.sleep(PLAYER_SAVE_MS)
        ids.forEach { id ->
            listOf("$id.json", "$id.json.bak").forEach { file ->
                runCatching { Files.deleteIfExists(Path.of("universe", "players", file)) }
            }
        }
    }

    // --- Reports ---

    /**
     * Where the report on [name]'s last failure is written.
     */
    fun failureFile(name: String): Path = FAILURES.resolve(slug(name) + ".txt").toAbsolutePath()

    private fun writeReports(results: List<ScenarioResult>) {
        runCatching {
            val dir = RESULTS.also(Files::createDirectories)
            Files.writeString(dir.resolve("latest.json"), ScenarioReports.json(results))
            Files.writeString(dir.resolve("latest.xml"), ScenarioReports.junit(results, this))
            if (Files.isDirectory(FAILURES)) deleteRecursively(FAILURES)
            results.filter { !it.passed }.forEach { result ->
                Files.createDirectories(FAILURES)
                Files.writeString(failureFile(result.name), ScenarioReports.failureReport(result, this))
            }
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

        /**
         * The system property naming the [ScenarioCatalog] class.
         */
        const val CATALOG_PROPERTY = "puppet.catalog"

        /**
         * The system property listing the folders the scenarios are compiled to, separated as a class path is. Set,
         * the scenarios load in their own class loader and can be reloaded; unset, they must be on the class path.
         */
        const val CLASSES_PROPERTY = "puppet.scenarioClasses"

        /**
         * The system property listing the scenarios' source folders, so reports can name the file a failure is in.
         */
        const val SOURCES_PROPERTY = "puppet.scenarioSources"

        private val RESULTS: Path = Path.of("scenario-results")
        private val FAILURES: Path = RESULTS.resolve("failures")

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
        private const val SLUG_LENGTH = 80
        private val SETTLED_STATES = setOf(ScenarioProgress.State.PASSED, ScenarioProgress.State.FAILED)

        private fun paths(property: String): List<Path> = System.getProperty(property).orEmpty()
            .split(File.pathSeparatorChar)
            .filter { it.isNotBlank() }
            .map { Path.of(it).toAbsolutePath() }

        private fun slug(name: String) =
            name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(SLUG_LENGTH).ifEmpty { "scenario" }
    }
}
