package net.civhorizons.puppet.junit

import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * A scenario as the dev server lists it.
 *
 * @param fileName the suite's source file, without its folder
 * @param line the line of the suite that creates the scenario
 */
internal data class ListedScenario(
    val suiteClass: String,
    val suite: String,
    val name: String,
    val fileName: String?,
    val line: Int?,
)

/**
 * Talks to the Puppet plugin's control endpoint on the dev server.
 */
internal class PuppetClient(private val port: Int) {

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()
    private val base = "http://127.0.0.1:$port"

    /**
     * Load the recompiled scenarios, if the server can.
     */
    fun reload() {
        val request = HttpRequest.newBuilder(URI("$base/scenarios/reload")).POST(HttpRequest.BodyPublishers.noBody())
        val reply = send(request)
        if (reply.statusCode() !in OK) {
            throw PuppetServerException("The dev server couldn't reload the scenarios: ${reply.body().trim()}")
        }
    }

    fun list(): List<ListedScenario> {
        val reply = send(HttpRequest.newBuilder(URI("$base/scenarios?format=tsv")).GET())
        if (reply.statusCode() !in OK) {
            throw PuppetServerException("The dev server couldn't list the scenarios: ${reply.body().trim()}")
        }
        return parseListing(reply.body())
    }

    /**
     * Run [names], [parallel] at once, and hand each line the server streams back to [onLine], split into fields.
     */
    fun run(names: List<String>, parallel: Int, onLine: (List<String>) -> Unit) {
        val query = names.joinToString("&") { "name=" + URLEncoder.encode(it, StandardCharsets.UTF_8) }
        val uri = URI("$base/scenarios/run?format=stream&parallel=$parallel&$query")
        val request = HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build()
        val reply = try {
            http.send(request, HttpResponse.BodyHandlers.ofLines())
        } catch (e: IOException) {
            throw unreachable(e)
        }
        if (reply.statusCode() !in OK) {
            val body = reply.body().use { lines -> lines.toList().joinToString("\n") }
            throw PuppetServerException("The dev server refused the run: ${body.trim()}")
        }
        reply.body().use { lines -> lines.filter { it.isNotBlank() }.forEach { onLine(Fields.split(it)) } }
    }

    /**
     * Stop the run in progress, if any. Never throws.
     */
    fun cancel() {
        runCatching {
            val request = HttpRequest.newBuilder(URI("$base/scenarios/cancel"))
                .POST(HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(CONNECT_SECONDS)).build()
            http.send(request, HttpResponse.BodyHandlers.discarding())
        }
    }

    private fun send(builder: HttpRequest.Builder): HttpResponse<String> = try {
        http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    } catch (e: IOException) {
        throw unreachable(e)
    }

    private fun unreachable(e: IOException): PuppetServerException {
        val why = if (e is ConnectException) "nothing is listening" else e.toString()
        return PuppetServerException(
            "No dev server with the Puppet plugin is answering on $base ($why). Start the server (the runServer " +
                "task, or your IDE's run configuration for it) and run the scenarios again, or run " +
                "./gradlew runScenarios to start one just for them.",
            e,
        )
    }

    private companion object {
        const val CONNECT_SECONDS = 5L
        val OK = 200..299
    }
}

/**
 * The scenarios in a `format=tsv` listing.
 */
internal fun parseListing(text: String): List<ListedScenario> = text.lines().filter { it.isNotBlank() }.map { line ->
    val (suiteClass, suite, name, fileName, scenarioLine) = Fields.split(line)
    ListedScenario(suiteClass, suite, name, fileName.ifEmpty { null }, scenarioLine.toIntOrNull())
}

class PuppetServerException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * The control endpoint's line format: fields separated by tabs, with backslash, tab and newline escaped.
 */
internal object Fields {
    fun split(line: String): List<String> = line.split('\t').map(::unescape)

    private fun unescape(text: String): String {
        if ('\\' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                out.append(
                    when (text[i + 1]) {
                        't' -> '\t'
                        'n' -> '\n'
                        else -> text[i + 1]
                    },
                )
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }
}
