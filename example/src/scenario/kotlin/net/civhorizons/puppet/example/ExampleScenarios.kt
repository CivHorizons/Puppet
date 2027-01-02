package net.civhorizons.puppet.example

import net.civhorizons.puppet.scenario.ScenarioCatalog
import net.civhorizons.puppet.scenario.ScenarioRegistry

/**
 * Every suite of the example's scenarios. `puppet { catalog = ... }` in build.gradle.kts names this class.
 */
class ExampleScenarios : ScenarioCatalog {
    override fun register(scenarios: ScenarioRegistry) {
        scenarios.suite(HelloScenarios())
        scenarios.suite(JoinScenarios())
        scenarios.suite(ScreenScenarios())
    }
}
