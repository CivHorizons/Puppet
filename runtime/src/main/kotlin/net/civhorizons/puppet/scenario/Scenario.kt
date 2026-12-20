package net.civhorizons.puppet.scenario

import org.junit.platform.commons.annotation.Testable

/**
 * Marks a function of a [ScenarioSuite] as a scenario: a scripted test in which puppets act in a throwaway world and
 * the scenario checks what the server did. The function's name is the scenario's name, so write it as a sentence in
 * backticks; the JVM doesn't allow `. ; [ ] / < > : \` in it. It returns what [scenario] builds:
 *
 * ```
 * @Scenario
 * fun `a member walking in sets off no alert`() = scenario { ... }
 * ```
 *
 * IDEs show a run icon beside each one, which runs it alone through the Puppet JUnit engine.
 *
 * @param ownWorld whether it runs in a world of its own instead of sharing one with other scenarios. Scenarios that
 * pause the world or change its time need it.
 */
@Testable
@Target(AnnotationTarget.FUNCTION)
@MustBeDocumented
annotation class Scenario(val ownWorld: Boolean = false)

/**
 * What a [Scenario] function does, as [scenario] builds it.
 */
class ScenarioScript(val body: (ScenarioContext) -> Unit) {

    /**
     * Where the scenario is written: the suite's line that builds it.
     */
    val source: SourceLocation? = declaringSuiteFrame()
}

/**
 * A line of a scenario's source.
 *
 * @param className the suite class
 * @param fileName the source file's name, without its folder
 */
data class SourceLocation(val className: String, val fileName: String?, val line: Int)

/**
 * A scenario that uses Puppet's own steps.
 */
fun scenario(body: ScenarioContext.() -> Unit) = ScenarioScript { it.body() }

/**
 * A scenario that uses a plugin's own steps: [context] wraps Puppet's context in the plugin's, usually a class that
 * delegates to it, such as `class MyScenarioContext(base: ScenarioContext) : ScenarioContext by base`.
 */
fun <C : ScenarioContext> scenario(context: (ScenarioContext) -> C, body: C.() -> Unit) =
    ScenarioScript { context(it).body() }

/**
 * A scenario as loaded from its suite's [Scenario] function.
 */
class LoadedScenario(
    val name: String,
    val ownWorld: Boolean,
    val body: (ScenarioContext) -> Unit,
    val source: SourceLocation?,
)

/**
 * A step that ran: what it did, how long it took, and why it failed, if it did.
 *
 * @param line the line of the scenario's suite where a failed step was called
 */
data class StepResult(val description: String, val millis: Long, val failure: String? = null, val line: Int? = null)

class ScenarioFailed(val step: String, cause: Throwable) : RuntimeException("$step: ${cause.message}", cause)

/**
 * A group of related scenarios: a class whose [Scenario] functions are its scenarios, in the order they are written.
 * A plugin's [ScenarioCatalog] registers each of its suites. Mark each one [Scenarios] so IDEs offer to run it.
 */
interface ScenarioSuite

/**
 * Marks a [ScenarioSuite] class as tests, so IDEs show a run icon beside it, to run all of its scenarios. They run
 * through the Puppet JUnit engine, as `./gradlew scenarioTest` does. IDEs only look for this on the class itself, not
 * on what it implements.
 */
@Testable
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
annotation class Scenarios

private val walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)

// Scenarios are made while their suite is: the first frame in a suite class is the line that makes this one
private fun declaringSuiteFrame(): SourceLocation? = walker.walk { frames ->
    frames.filter { ScenarioSuite::class.java.isAssignableFrom(it.declaringClass) }
        .findFirst()
        .map { SourceLocation(it.className, it.fileName, it.lineNumber) }
        .orElse(null)
}

/**
 * The line of [suiteClass] that the current thread is in, if it is in one, such as the scenario line that called a
 * step.
 */
internal fun currentLineIn(suiteClass: String): Int? = walker.walk { frames ->
    frames.filter { it.className == suiteClass || it.className.startsWith("$suiteClass$") }
        .findFirst()
        .map { it.lineNumber }
        .orElse(null)
}

/**
 * The line of [suiteClass] in [error]'s stack, if any.
 */
internal fun lineIn(suiteClass: String, error: Throwable): Int? = generateSequence(error) { it.cause }
    .flatMap { it.stackTrace.asSequence() }
    .firstOrNull { it.className == suiteClass || it.className.startsWith("$suiteClass$") }
    ?.lineNumber

/**
 * The [Scenario] functions of [suite], in the order they are written.
 */
internal fun loadScenarios(suite: ScenarioSuite): List<LoadedScenario> {
    val type = suite.javaClass
    return type.declaredMethods.filter { it.isAnnotationPresent(Scenario::class.java) }.map { method ->
        require(method.parameterCount == 0 && ScenarioScript::class.java.isAssignableFrom(method.returnType)) {
            "${type.simpleName}.${method.name} is a @Scenario, so it must take nothing and return scenario { ... }"
        }
        method.isAccessible = true
        val script = method.invoke(suite) as ScenarioScript
        val options = method.getAnnotation(Scenario::class.java)
        LoadedScenario(method.name, options.ownWorld, script.body, script.source)
    }.sortedBy { it.source?.line ?: Int.MAX_VALUE }
}
