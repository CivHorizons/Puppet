package net.civhorizons.puppet.http

import com.hypixel.hytale.server.core.universe.Universe
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.scenario.ScenarioReports
import net.civhorizons.puppet.scenario.ScenarioRunner
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A small HTTP API on localhost, so scripts and Claude can drive puppets and run scenarios. Plain text in and out;
 * add `format=json` to a scenario run for JSON.
 *
 * - `GET  /scenarios`: the scenario names
 * - `POST /scenarios/run[?name=...&name=...&parallel=N]`: run some or all, and return the results
 * - `POST /scenarios/cancel`: stop the run in progress
 * - `GET  /puppets`: the puppets online
 * - `POST /puppets/{name}/spawn[?world=...&x=..&y=..&z=..]`
 * - `POST /puppets/{name}/remove`
 * - `POST /puppets/{name}/command` with the command as the body, `POST /puppets/{name}/say` with text
 * - `GET  /puppets/{name}/events`: everything the puppet was sent, oldest first
 */
@Suppress("TooManyFunctions")
class ControlServer(private val port: Int, private val puppets: Puppets, private val scenarios: ScenarioRunner) {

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
                Reply(STATUS_CONFLICT, e.message ?: "Conflict")
            } catch (e: Exception) {
                PuppetPlugin.LOGGER.atWarning().withCause(e).log("Puppet request failed")
                Reply(STATUS_ERROR, e.toString())
            }
            val bytes = reply.body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", reply.contentType)
            exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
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
        method == "GET" && path == listOf("scenarios") -> Reply(body = scenarios.names.joinToString("\n") + "\n")
        method == "POST" && path == listOf("scenarios", "run") -> runScenarios(query)
        method == "POST" && path == listOf("scenarios", "cancel") -> cancelScenarios()
        else -> Reply(STATUS_NOT_FOUND, "Unknown request $method /${path.joinToString("/")}\n")
    }

    private fun cancelScenarios(): Reply {
        val wasRunning = scenarios.isRunning
        scenarios.cancel()
        return Reply(body = if (wasRunning) "Cancelling the run\n" else "Nothing is running\n")
    }

    private fun runScenarios(query: Map<String, List<String>>): Reply {
        val names = query["name"].orEmpty().ifEmpty { scenarios.names }
        val results = scenarios.run(names, query["parallel"]?.firstOrNull()?.toIntOrNull() ?: 1)
        val status = if (results.all { it.passed }) STATUS_OK else STATUS_FAILED
        return if (query["format"]?.firstOrNull() == "json") {
            Reply(status, ScenarioReports.json(results), "application/json")
        } else {
            Reply(status, ScenarioReports.text(results))
        }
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
            "POST click" -> click(puppet, query["selector"]?.firstOrNull(), body)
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
            page.values.forEach { (selector, value) -> appendLine("$selector = $value") }
            page.bindings.forEach { (selector, data) -> appendLine("click $selector -> $data") }
        }
    }

    private fun spawn(name: String, query: Map<String, List<String>>): Reply {
        val worldName = query["world"]?.firstOrNull()
        val world = worldName?.let { Universe.get().getWorld(it) ?: throw IllegalArgumentException("No world $it") }
        val puppet = puppets.spawn(name, world).get(SPAWN_SECONDS, TimeUnit.SECONDS)
        val coordinates = listOf("x", "y", "z").map { query[it]?.firstOrNull()?.toDoubleOrNull() }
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

    private class Reply(
        val status: Int = STATUS_OK,
        val body: String,
        val contentType: String = "text/plain; charset=utf-8",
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
