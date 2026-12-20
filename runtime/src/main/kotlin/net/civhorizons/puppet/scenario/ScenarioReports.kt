package net.civhorizons.puppet.scenario

/**
 * Scenario results as JSON, for scripts, as JUnit XML, for anything that reads test reports, and as text, for a
 * person at a terminal. Failures name the scenario's file and line, as `path:line`, which terminals and IDEs link.
 */
object ScenarioReports {

    fun json(results: List<ScenarioResult>): String = buildString {
        append("{\"passed\":").append(results.all { it.passed })
        append(",\"scenarios\":[")
        results.forEachIndexed { i, result ->
            if (i > 0) append(',')
            append("{\"name\":").append(quote(result.name))
            append(",\"suite\":").append(quote(result.suite))
            append(",\"passed\":").append(result.passed)
            append(",\"millis\":").append(result.millis)
            result.source?.let { append(",\"line\":").append(it.line) }
            append(",\"steps\":[")
            result.steps.forEachIndexed { j, step ->
                if (j > 0) append(',')
                append("{\"step\":").append(quote(step.description))
                append(",\"millis\":").append(step.millis)
                step.failure?.let { append(",\"failure\":").append(quote(it)) }
                step.line?.let { append(",\"line\":").append(it) }
                append('}')
            }
            append(']')
            result.snapshot?.let { append(",\"snapshot\":").append(quote(it)) }
            append('}')
        }
        append("]}")
    }

    fun junit(results: List<ScenarioResult>, runner: ScenarioRunner? = null): String = buildString {
        val failures = results.count { !it.passed }
        val seconds = results.sumOf { it.millis } / MILLIS_PER_SECOND
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<testsuite name="PuppetScenarios" tests="${results.size}" failures="$failures" """)
        append("""time="$seconds">""").append('\n')
        results.forEach { result ->
            val className = result.source?.className ?: result.suite.ifEmpty { "PuppetScenarios" }
            append("""  <testcase classname="${xml(className)}" name="${xml(result.name)}" """)
            append("""time="${result.millis / MILLIS_PER_SECOND}">""").append('\n')
            result.failure?.let { failed ->
                append("    <failure message=\"${xml(failed.failure.orEmpty())}\">")
                append(xml(failureText(result, runner)))
                append("</failure>\n")
            }
            append("  </testcase>\n")
        }
        append("</testsuite>\n")
    }

    /**
     * A result as lines of text, for a person reading a terminal.
     */
    fun text(results: List<ScenarioResult>, runner: ScenarioRunner? = null): String = buildString {
        results.forEach { result ->
            append(if (result.passed) "PASS " else "FAIL ").append(result.name)
            append(" (").append(result.millis).append(" ms)\n")
            if (!result.passed) {
                result.steps.forEach { append("    ").append(stepLine(it)).append('\n') }
                where(result, runner)?.let { append("    at ").append(it).append('\n') }
                if (result.snapshot != null && runner != null) {
                    append("    what it left behind: ").append(runner.failureFile(result.name)).append('\n')
                }
            }
        }
        append("${results.count { it.passed }}/${results.size} passed\n")
    }

    /**
     * Several runs of the same scenarios: how often each passed, the ones that only sometimes pass first.
     */
    fun repeated(runs: List<List<ScenarioResult>>, runner: ScenarioRunner? = null): String = buildString {
        val byName = runs.flatten().groupBy { it.name }
        val flaky = byName.filterValues { results -> results.any { it.passed } && results.any { !it.passed } }
        val broken = byName.filterValues { results -> results.none { it.passed } }
        append("${runs.size} runs of ${byName.size} scenarios\n")
        flaky.forEach { (name, results) ->
            append("FLAKY ").append(name).append(": passed ${results.count { it.passed }} of ${results.size}\n")
            val failed = results.first { !it.passed }
            failed.failure?.let { append("    first failure: ").append(stepLine(it)).append('\n') }
            where(failed, runner)?.let { append("    at ").append(it).append('\n') }
        }
        broken.forEach { (name, results) ->
            append("FAIL ").append(name).append(": failed all ${results.size}\n")
            results.first().failure?.let { append("    ").append(stepLine(it)).append('\n') }
            where(results.first(), runner)?.let { append("    at ").append(it).append('\n') }
        }
        val steady = byName.size - flaky.size - broken.size
        append("$steady passed every time, ${flaky.size} flaky, ${broken.size} failed every time\n")
    }

    /**
     * Everything known about a failed scenario, for its own file.
     */
    fun failureReport(result: ScenarioResult, runner: ScenarioRunner? = null): String = buildString {
        append("FAIL ").append(result.name).append(" (").append(result.millis).append(" ms)\n")
        if (result.suite.isNotEmpty()) append("Suite: ").append(result.suite).append('\n')
        where(result, runner)?.let { append("At: ").append(it).append('\n') }
        append("\nSteps:\n")
        result.steps.forEach { append("  ").append(stepLine(it)).append('\n') }
        result.snapshot?.let { append("\nWhat it left behind:\n").append(it) }
    }

    /**
     * A failure as one block of text: the steps, where it failed and what it left behind.
     */
    fun failureText(result: ScenarioResult, runner: ScenarioRunner? = null): String = buildString {
        result.steps.forEach { append(stepLine(it)).append('\n') }
        where(result, runner)?.let { append("at ").append(it).append('\n') }
        result.snapshot?.let { append('\n').append(it) }
    }

    /**
     * Where [result] failed, as `path:line`, or where the scenario is written if the failing step's line is unknown.
     */
    fun where(result: ScenarioResult, runner: ScenarioRunner? = null): String? {
        val source = result.source ?: return null
        val line = result.failure?.line ?: source.line
        return (runner?.sourceFile(source)?.toString() ?: source.fileName)?.let { "$it:$line" }
    }

    private fun stepLine(step: StepResult) =
        (if (step.failure == null) "ok   " else "FAIL ") + step.description + (step.failure?.let { " -> $it" } ?: "")

    private fun quote(text: String): String = buildString {
        append('"')
        text.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c < ' ' -> append(String.format("\\u%04x", c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    private fun xml(text: String) = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private const val MILLIS_PER_SECOND = 1000.0
}
