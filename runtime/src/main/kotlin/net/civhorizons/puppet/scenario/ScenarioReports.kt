package net.civhorizons.puppet.scenario

/**
 * Scenario results as JSON, for scripts, and as JUnit XML, for anything that reads test reports.
 */
object ScenarioReports {

    fun json(results: List<ScenarioResult>): String = buildString {
        append("{\"passed\":").append(results.all { it.passed })
        append(",\"scenarios\":[")
        results.forEachIndexed { i, result ->
            if (i > 0) append(',')
            append("{\"name\":").append(quote(result.name))
            append(",\"passed\":").append(result.passed)
            append(",\"millis\":").append(result.millis)
            append(",\"steps\":[")
            result.steps.forEachIndexed { j, step ->
                if (j > 0) append(',')
                append("{\"step\":").append(quote(step.description))
                append(",\"millis\":").append(step.millis)
                step.failure?.let { append(",\"failure\":").append(quote(it)) }
                append('}')
            }
            append("]}")
        }
        append("]}")
    }

    fun junit(results: List<ScenarioResult>): String = buildString {
        val failures = results.count { !it.passed }
        val seconds = results.sumOf { it.millis } / MILLIS_PER_SECOND
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<testsuite name="PuppetScenarios" tests="${results.size}" failures="$failures" """)
        append("""time="$seconds">""").append('\n')
        results.forEach { result ->
            append("""  <testcase name="${xml(result.name)}" time="${result.millis / MILLIS_PER_SECOND}">""")
            append('\n')
            result.failure?.let { failed ->
                append("    <failure message=\"${xml(failed.failure.orEmpty())}\">")
                append(xml(result.steps.joinToString("\n") { step -> stepLine(step) }))
                append("</failure>\n")
            }
            append("  </testcase>\n")
        }
        append("</testsuite>\n")
    }

    /**
     * A result as lines of text, for a person reading a terminal.
     */
    fun text(results: List<ScenarioResult>): String = buildString {
        results.forEach { result ->
            append(if (result.passed) "PASS " else "FAIL ").append(result.name)
            append(" (").append(result.millis).append(" ms)\n")
            if (!result.passed) result.steps.forEach { append("    ").append(stepLine(it)).append('\n') }
        }
        append("${results.count { it.passed }}/${results.size} passed\n")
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
