package net.civhorizons.puppet.http

import com.hypixel.hytale.server.core.universe.Universe
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.scenario.Reload
import net.civhorizons.puppet.scenario.RunListener
import net.civhorizons.puppet.scenario.ScenarioReports
import net.civhorizons.puppet.scenario.ScenarioResult
import net.civhorizons.puppet.scenario.ScenarioRunner
import net.civhorizons.puppet.scenario.ScenarioWatcher
import java.io.IOException
import java.io.Writer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A small HTTP API on localhost, so scripts, the JUnit engine and Claude can drive puppets and run scenarios. Plain
 * text in and out.
 *
 * - `GET  /scenarios`: the scenario names; `format=tsv` adds each one's suite and source
 * - `POST /scenarios/run`: run scenarios and return the results. Pick them with `name=...` (repeatable), `suite=...`,
 *   `match=<glob>` and `failed=true`; none picks all. Also `parallel=N`, `repeat=N`, and `format=json` or
 *   `format=stream` (a line as each starts and finishes, see [StreamFormat])
 * - `POST /scenarios/reload`: load recompiled scenarios
 * - `GET  /scenarios/watch[?parallel=N]`: stays open, and each time the scenarios are recompiled, runs the suites that
 *   changed and writes the results
 * - `POST /scenarios/cancel`: stop the run in progress
 * - `GET  /puppets`: the puppets online
 * - `POST /puppets/{name}/spawn[?world=...&x=..&y=..&z=..]`
 * - `POST /puppets/{name}/remove`
 * - `POST /puppets/{name}/command` with the command as the body, `POST /puppets/{name}/say` with text
 * - `GET  /puppets/{name}/events`: everything the puppet was sent, oldest first
 * - `GET  /puppets/{name}/huds` and `GET /puppets/{name}/map`: what its HUDs and map show
 * - `GET  /puppets/{name}/page`, `POST /puppets/{name}/click?selector=...` with the value as the body
 */
@Suppress("TooManyFunctions")
class ControlServer(
    private val port: Int,
    private val puppets: Puppets,
    private val scenarios: ScenarioRunner,
    private val watcher: ScenarioWatcher,
) {

    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    fun start() {
        val pool = Executors.newCachedThreadPool { Thread(it, "Puppet-Http").apply { isDaemon = true } }
        val http = runCatching { HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0) }
            .getOrElse {
                PuppetPlugin.LOGGER.atWarning().withCause(it).log("Puppet control endpoint couldn't use port %d", port)
                pool.shutdown()
                return
            }
        http.executor = pool
        http.createContext("/") { exchange -> handle(exchange) }
        http.start()
        server = http
        executor = pool
        PuppetPlugin.LOGGER.atInfo().log("Puppet control endpoint on http://127.0.0.1:%d", port)
    }

    fun stop() {
        server?.stop(0)
        executor?.shutdownNow()
        executor?.awaitTermination(1, TimeUnit.SECONDS)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val reply = try {
                route(exchange)
            } catch (e: IllegalArgumentException) {
                Reply(STATUS_BAD_REQUEST, e.message ?: "Bad request")
            } catch (e: IllegalStateException) {
                Reply(STATUS_CONFLICT, (e.message ?: "Conflict") + "\n")
            } catch (e: Exception) {
                PuppetPlugin.LOGGER.atWarning().withCause(e).log("Puppet request failed")
                Reply(STATUS_ERROR, e.toString())
            }
            exchange.responseHeaders.add("Content-Type", reply.contentType)
            val stream = reply.stream
            if (stream != null) {
                // Chunked, so each line reaches the client as it is written
                exchange.sendResponseHeaders(reply.status, 0)
                val writer = exchange.responseBody.writer(StandardCharsets.UTF_8)
                try {
                    stream(writer)
                } catch (_: IOException) {
                    // The client went away
                }
                runCatching { writer.flush() }
            } else {
                val bytes = reply.body.toByteArray(StandardCharsets.UTF_8)
                exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
    }

    private fun route(exchange: HttpExchange): Reply {
        val path = exchange.requestURI.path.trim('/').split('/').filter { it.isNotEmpty() }
        val query = parseQuery(exchange.requestURI.rawQuery)
        val method = exchange.requestMethod
        return when {
            path.firstOrNull() == "scenarios" -> scenarioRoute(method, path, query)
            method == "GET" && path == listOf("puppets") ->
                Reply(body = puppets.all.joinToString("\n") { "${it.name} ${it.uuid}" } + "\n")
            method == "POST" && path.size == PUPPET_PATH && path[0] == "puppets" && path[2] == "spawn" ->
                spawn(path[1], query)
            path.size == PUPPET_PATH && path[0] == "puppets" -> puppetAction(method, path[1], path[2], query, exchange)
            else -> Reply(STATUS_NOT_FOUND, "Unknown request $method /${path.joinToString("/")}\n")
        }
    }

    private fun scenarioRoute(method: String, path: List<String>, query: Map<String, List<String>>): Reply = when {
        method == "GET" && path == listOf("scenarios") -> listScenarios(query)
        method == "POST" && path == listOf("scenarios", "run") -> runScenarios(query)
        method == "POST" && path == listOf("scenarios", "reload") -> reloadScenarios()
        method == "GET" && path == listOf("scenarios", "watch") -> watch(query)
        method == "POST" && path == listOf("scenarios", "cancel") -> cancelScenarios()
        else -> Reply(STATUS_NOT_FOUND, "Unknown request $method /${path.joinToString("/")}\n")
    }

    private fun listScenarios(query: Map<String, List<String>>): Reply {
        if (query.first("format") != "tsv") return Reply(body = scenarios.names.joinToString("\n") + "\n")
        return Reply(body = StreamFormat.listing(scenarios))
    }

    private fun cancelScenarios(): Reply {
        val wasRunning = scenarios.isRunning
        scenarios.cancel()
        return Reply(body = if (wasRunning) "Cancelling the run\n" else "Nothing is running\n")
    }

    private fun reloadScenarios(): Reply {
        if (!scenarios.reloadable) return Reply(body = "Not reloadable: scenarios load with the server\n")
        val reload = scenarios.reload()
        return Reply(body = "Reloaded ${reload.scenarios} scenarios. ${describe(reload)}\n")
    }

    private fun runScenarios(query: Map<String, List<String>>): Reply {
        val names = selected(query)
        val parallel = query.first("parallel")?.toIntOrNull() ?: 1
        val times = query.first("repeat")?.toIntOrNull() ?: 1
        val format = query.first("format")
        return when {
            format == "stream" -> Reply(stream = { out -> stream(out, names, parallel, times) })
            times > 1 -> {
                val runs = scenarios.runRepeatedly(names, parallel, times)
                Reply(status(runs.flatten()), ScenarioReports.repeated(runs, scenarios))
            }
            else -> {
                val results = scenarios.run(names, parallel)
                if (format == "json") {
                    Reply(status(results), ScenarioReports.json(results), "application/json")
                } else {
                    Reply(status(results), ScenarioReports.text(results, scenarios))
                }
            }
        }
    }

    private fun status(results: List<ScenarioResult>) = if (results.all { it.passed }) STATUS_OK else STATUS_FAILED

    // One line as each scenario starts and finishes, for the JUnit engine
    @Suppress("TooGenericExceptionCaught")
    private fun stream(out: Writer, names: List<String>, parallel: Int, times: Int) {
        // A client that goes away, such as a test run that was stopped, stops the scenarios too
        val send = { text: String ->
            try {
                write(out, text)
            } catch (_: IOException) {
                scenarios.cancel()
            }
        }
        val listener = object : RunListener {
            override fun started(name: String) = send(StreamFormat.line("started", name))

            override fun finished(result: ScenarioResult) = send(StreamFormat.finished(result, scenarios))
        }
        try {
            val results = scenarios.runRepeatedly(names, parallel, times, listener).flatten()
            write(out, StreamFormat.line("done", "${results.count { it.passed }}/${results.size}"))
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            write(out, StreamFormat.line("error", e.message ?: e.toString()))
        }
    }

    private fun watch(query: Map<String, List<String>>): Reply {
        if (!scenarios.reloadable) return Reply(STATUS_CONFLICT, "Not reloadable: scenarios load with the server\n")
        val parallel = query.first("parallel")?.toIntOrNull() ?: 1
        return Reply(stream = { out -> watchLoop(out, parallel) })
    }

    private fun watchLoop(out: Writer, parallel: Int) {
        val reloads = LinkedBlockingQueue<Result<Reload>>()
        val listener = object : ScenarioWatcher.Listener {
            override fun reloaded(reload: Reload) {
                reloads += Result.success(reload)
            }

            override fun failed(message: String) {
                reloads += Result.failure(IllegalStateException(message))
            }
        }
        watcher.addListener(listener)
        try {
            write(out, "Watching. Recompile the scenarios (./gradlew compileScenarioKotlin) to run what changed.\n")
            while (true) {
                reloads.take().fold({ runChanged(out, it, parallel) }, { write(out, "${it.message}\n") })
            }
        } catch (_: InterruptedException) {
            // The server is stopping
        } finally {
            watcher.removeListener(listener)
        }
    }

    private fun runChanged(out: Writer, reload: Reload, parallel: Int) {
        if (reload.suites.isEmpty()) return write(out, "Reloaded, but no suite changed\n")
        val names = if (reload.everything) scenarios.names else reload.suites.flatMap { scenarios.select(it) }
        write(out, "Reloaded. ${describe(reload)} Running ${names.size} scenarios...\n")
        val report = runCatching { ScenarioReports.text(scenarios.run(names, parallel), scenarios) }
            .getOrElse { "Couldn't run them: ${it.message}\n" }
        write(out, report)
    }

    private fun describe(reload: Reload) = when {
        reload.suites.isEmpty() -> "Nothing changed."
        reload.everything -> "Something every suite uses changed."
        else -> "Changed: ${reload.suites.joinToString()}."
    }

    private fun selected(query: Map<String, List<String>>): List<String> {
        val named = query["name"].orEmpty()
        val suite = query.first("suite")
        val match = query.first("match")
        val failed = query.first("failed") == "true"
        if (named.isNotEmpty()) return named
        return scenarios.select(suite, match, failed).also {
            require(it.isNotEmpty() || (suite == null && match == null && !failed)) { "No scenario matches\n" }
        }
    }

    private fun write(out: Writer, text: String) {
        out.write(text)
        out.flush()
    }

    private fun puppetAction(
        method: String,
        name: String,
        action: String,
        query: Map<String, List<String>>,
        exchange: HttpExchange,
    ): Reply {
        val puppet = puppets[name] ?: return Reply(STATUS_NOT_FOUND, "No puppet called $name\n")
        val body by lazy { exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8).trim() }
        return when ("$method $action") {
            "POST remove" -> Reply(body = "Removed ${puppets.remove(name)}\n")
            "POST command" -> Reply(body = "Ran /${body.removePrefix("/")}\n").also { puppet.command(body) }
            "POST say" -> Reply(body = "Said $body\n").also { puppet.say(body) }
            "GET events" -> Reply(body = puppet.events.joinToString("\n") + "\n")
            "GET page" -> Reply(body = describePage(puppet))
            "GET huds" -> Reply(body = describeHuds(puppet))
            "GET map" -> Reply(body = describeMap(puppet))
            "POST click" -> click(puppet, query.first("selector"), body)
            else -> Reply(STATUS_NOT_FOUND, "Unknown puppet action $method $action\n")
        }
    }

    private fun click(puppet: Puppet, selector: String?, value: String): Reply = when {
        selector == null -> Reply(STATUS_BAD_REQUEST, "Name a selector\n")
        puppet.click(selector, value.ifEmpty { null }) -> Reply(body = "Clicked $selector\n")
        else -> Reply(STATUS_NOT_FOUND, "${puppet.name}'s page binds nothing to $selector\n")
    }

    private fun describePage(puppet: Puppet): String {
        val page = puppet.page ?: return "No page open\n"
        return buildString {
            appendLine(page.key ?: "?")
            page.snapshot().forEach { (selector, value) -> appendLine("$selector = $value") }
            page.bindings.forEach { (selector, data) -> appendLine("click $selector -> $data") }
        }
    }

    private fun describeHuds(puppet: Puppet): String {
        val huds = puppet.huds.values.ifEmpty { return "No HUDs\n" }
        return buildString {
            huds.forEach { hud ->
                appendLine(hud.key)
                hud.snapshot().forEach { (selector, value) -> appendLine("  $selector = $value") }
            }
        }
    }

    private fun describeMap(puppet: Puppet): String = buildString {
        appendLine("${puppet.map.chunkCount} chunks drawn")
        puppet.map.markers.values.forEach { marker ->
            val at = marker.position
            appendLine("%s \"%s\" at %.1f, %.1f, %.1f".format(marker.id, marker.name, at.x, at.y, at.z))
        }
    }

    private fun spawn(name: String, query: Map<String, List<String>>): Reply {
        val worldName = query.first("world")
        val world = worldName?.let { Universe.get().getWorld(it) ?: throw IllegalArgumentException("No world $it") }
        val puppet = puppets.spawn(name, world).get(SPAWN_SECONDS, TimeUnit.SECONDS)
        val coordinates = listOf("x", "y", "z").map { query.first(it)?.toDoubleOrNull() }
        if (coordinates.all { it != null }) {
            val (x, y, z) = coordinates.map { it!! }
            puppet.teleport(x, y, z, world).get(SPAWN_SECONDS, TimeUnit.SECONDS)
        }
        return Reply(body = "Spawned ${puppet.name} ${puppet.uuid}\n")
    }

    private fun parseQuery(raw: String?): Map<String, List<String>> = raw.orEmpty()
        .split('&')
        .filter { it.isNotEmpty() }
        .map { part ->
            val (key, value) = part.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            URLDecoder.decode(key, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
        }
        .groupBy({ it.first }, { it.second })

    private fun Map<String, List<String>>.first(key: String): String? = get(key)?.firstOrNull()

    private class Reply(
        val status: Int = STATUS_OK,
        val body: String = "",
        val contentType: String = "text/plain; charset=utf-8",
        val stream: ((Writer) -> Unit)? = null,
    )

    private companion object {
        const val STATUS_OK = 200
        const val STATUS_BAD_REQUEST = 400
        const val STATUS_NOT_FOUND = 404
        const val STATUS_CONFLICT = 409
        const val STATUS_FAILED = 422
        const val STATUS_ERROR = 500
        const val PUPPET_PATH = 3
        const val SPAWN_SECONDS = 30L
    }
}

/**
 * The line format of `format=stream` and `format=tsv`: fields separated by tabs, with backslash, tab and newline
 * escaped as `\\`, `\t` and `\n`. A run streams
 *
 * - `started <name>`
 * - `finished <name> <PASS|FAIL> <millis> <failed step> <details> <line>`, where details are every step, where it
 *   failed and what it left behind, and line is the failing step's line in the suite's source, or the scenario's
 * - `done <passed>/<total>` at the end, or `error <message>` if the run couldn't start
 */
object StreamFormat {

    /**
     * Every scenario, a line each: suite class, suite name, scenario name, source file name and line.
     */
    fun listing(runner: ScenarioRunner): String = runner.progress.joinToString("") { scenario ->
        line(
            scenario.suiteClass, scenario.suite, scenario.name,
            scenario.source?.fileName.orEmpty(), scenario.source?.line?.toString().orEmpty(),
        )
    }

    fun line(vararg fields: String): String = fields.joinToString("\t") { escape(it) } + "\n"

    fun finished(result: ScenarioResult, runner: ScenarioRunner): String {
        val failure = result.failure
        val step = failure?.let { "${it.description}: ${it.failure}" }.orEmpty()
        val details = if (result.passed) "" else ScenarioReports.failureText(result, runner)
        val line = (failure?.line ?: result.source?.line)?.toString().orEmpty()
        return line("finished", result.name, if (result.passed) "PASS" else "FAIL", result.millis.toString(), step,
            details, line)
    }

    fun escape(text: String) = text.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")
}
