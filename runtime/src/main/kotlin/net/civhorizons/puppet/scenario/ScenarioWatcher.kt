package net.civhorizons.puppet.scenario

import net.civhorizons.puppet.PuppetPlugin
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Reloads the scenarios once their compiled classes stop changing, such as after `./gradlew compileScenarioKotlin`,
 * and tells its listeners what changed. A change during a run waits for the run to end.
 */
class ScenarioWatcher(private val runner: ScenarioRunner) {

    interface Listener {
        fun reloaded(reload: Reload)

        fun failed(message: String) {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val roots: List<Path> = System.getProperty(ScenarioRunner.CLASSES_PROPERTY).orEmpty()
        .split(File.pathSeparatorChar).filter { it.isNotBlank() }.map { Path.of(it).toAbsolutePath() }

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var service: WatchService? = null

    fun addListener(listener: Listener) {
        listeners += listener
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun start() {
        if (!runner.reloadable || roots.isEmpty()) return
        val watch = FileSystems.getDefault().newWatchService()
        service = watch
        thread = Thread({ watchLoop(watch) }, "Puppet-Watcher").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        thread?.interrupt()
        runCatching { service?.close() }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun watchLoop(watch: WatchService) {
        val keys = HashMap<WatchKey, Path>()
        var changedAt = 0L
        while (!Thread.currentThread().isInterrupted) {
            try {
                registerAll(watch, keys)
                val key = watch.poll(POLL_MS, TimeUnit.MILLISECONDS)
                if (key != null) {
                    handle(watch, keys, key)
                    changedAt = System.currentTimeMillis()
                } else if (changedAt > 0 && System.currentTimeMillis() - changedAt >= QUIET_MS && !runner.isRunning) {
                    changedAt = 0
                    reload()
                }
            } catch (_: InterruptedException) {
                return
            } catch (_: java.nio.file.ClosedWatchServiceException) {
                return
            } catch (e: Exception) {
                PuppetPlugin.LOGGER.atWarning().withCause(e).log("Watching the scenario classes failed")
            }
        }
    }

    // Watch folders as they appear, so a fresh compile's packages are watched too
    private fun handle(watch: WatchService, keys: MutableMap<WatchKey, Path>, key: WatchKey) {
        val dir = keys[key]
        key.pollEvents().forEach { event ->
            val child = (event.context() as? Path)?.let { dir?.resolve(it) }
            if (event.kind() == ENTRY_CREATE && child != null && Files.isDirectory(child)) {
                registerTree(watch, keys, child)
            }
        }
        if (!key.reset()) keys.remove(key)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun reload() {
        val reload = try {
            runner.reload()
        } catch (e: IllegalStateException) {
            // A run started in the meantime; the next change tries again
            PuppetPlugin.LOGGER.atInfo().log("Didn't reload the scenarios: %s", e.message)
            return
        } catch (e: Throwable) {
            val message = "Reloading the scenarios failed: $e"
            PuppetPlugin.LOGGER.atWarning().withCause(e).log("Reloading the scenarios failed")
            listeners.forEach { runCatching { it.failed(message) } }
            return
        }
        listeners.forEach { runCatching { it.reloaded(reload) } }
    }

    // Folders appear and disappear as Gradle cleans and compiles, so look for new ones every time
    private fun registerAll(watch: WatchService, keys: MutableMap<WatchKey, Path>) {
        roots.filter { root -> Files.isDirectory(root) && root !in keys.values }
            .forEach { registerTree(watch, keys, it) }
    }

    private fun registerTree(watch: WatchService, keys: MutableMap<WatchKey, Path>, top: Path) {
        Files.walk(top).use { paths ->
            paths.filter(Files::isDirectory).forEach { dir ->
                if (dir !in keys.values) keys[dir.register(watch, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY)] = dir
            }
        }
    }

    private companion object {
        const val POLL_MS = 250L

        // How long the classes must stay unchanged before they are reloaded, so a compile is finished
        const val QUIET_MS = 1000L
    }
}
