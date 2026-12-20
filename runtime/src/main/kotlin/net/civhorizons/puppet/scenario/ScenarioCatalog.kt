package net.civhorizons.puppet.scenario

/**
 * A plugin's list of scenario suites, and what it does around a run. The runner loads the one named by the
 * `puppet.catalog` system property, which the Puppet Gradle plugin sets from `puppet { catalog = "..." }`.
 *
 * The hooks run on the runner's threads. One that throws is logged and the run goes on.
 */
interface ScenarioCatalog {
    fun register(scenarios: ScenarioRegistry)

    /**
     * Before any scenario of a run starts.
     */
    fun beforeRun() {}

    /**
     * After a scenario has finished and cleaned up, pass or fail.
     */
    fun afterScenario(result: ScenarioResult) {}

    /**
     * After the last scenario of a run.
     */
    fun afterRun(results: List<ScenarioResult>) {}
}

/**
 * Where a [ScenarioCatalog] registers its suites.
 */
fun interface ScenarioRegistry {
    fun suite(suite: ScenarioSuite)
}
