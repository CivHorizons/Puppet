package net.civhorizons.puppet.example

import net.civhorizons.puppet.scenario.Scenario
import net.civhorizons.puppet.scenario.ScenarioSuite
import net.civhorizons.puppet.scenario.Scenarios
import net.civhorizons.puppet.scenario.scenario

/**
 * `/hello`.
 */
@Scenarios
class HelloScenarios : ScenarioSuite {

    @Scenario
    fun `hello on its own greets you by name`() = scenario {
        val player = puppet("Player")

        player.command("hello")
        player.expectChatText("Hello, ${player.name}!")
    }

    @Scenario
    fun `hello with a name greets that player, and nobody else`() = scenario {
        val alice = puppet("Alice")
        val bob = puppet("Bob", near = alice)
        val carol = puppet("Carol", near = alice)

        alice.command("hello ${bob.name}")
        bob.expectChatText("${alice.name} says hello!")
        carol.expectNoChatText("says hello")
    }

    @Scenario
    fun `hello to someone offline says so`() = scenario {
        val player = puppet("Player")

        player.command("hello Nobody")
        player.expectChatText("Nobody called Nobody is online")
    }
}
