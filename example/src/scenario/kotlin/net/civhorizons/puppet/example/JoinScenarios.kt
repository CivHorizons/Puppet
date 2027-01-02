package net.civhorizons.puppet.example

import com.hypixel.hytale.server.core.universe.world.World
import net.civhorizons.puppet.scenario.Scenario
import net.civhorizons.puppet.scenario.ScenarioSuite
import net.civhorizons.puppet.scenario.Scenarios
import net.civhorizons.puppet.scenario.pos
import net.civhorizons.puppet.scenario.scenario

// Longer than a server takes to get a player ready to join, and much shorter than a step may take
private const val BUSY_MS = 1000L

/**
 * Puppets joining a world that is slow to add them, as when several worlds are created at once.
 */
@Scenarios
class JoinScenarios : ScenarioSuite {

    @Scenario(ownWorld = true)
    fun `a puppet joins a world that is busy`() = scenario {
        world.keepBusy()
        val player = puppet("Player")

        player.command("hello")
        player.expectChatText("Hello, ${player.name}!")
    }

    @Scenario(ownWorld = true)
    fun `a puppet moves to a world that is busy`() = scenario {
        val player = puppet("Player")
        val other = createWorld()

        other.keepBusy()
        player.teleport(pos(3, 1, 3), other)
        expect("the puppet is in the other world") {
            if (player.puppet.world() !== other) fail("It is in ${player.puppet.world()?.name}")
        }
    }

    private fun World.keepBusy() = execute { Thread.sleep(BUSY_MS) }
}
