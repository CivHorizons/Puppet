package net.civhorizons.puppet.example

import net.civhorizons.puppet.scenario.Scenario
import net.civhorizons.puppet.scenario.ScenarioSuite
import net.civhorizons.puppet.scenario.Scenarios
import net.civhorizons.puppet.scenario.pos
import net.civhorizons.puppet.scenario.scenario

/**
 * What a player sees outside chat and pages: HUDs, titles, notifications and the map.
 */
@Scenarios
class ScreenScenarios : ScenarioSuite {

    @Scenario
    fun `a timer is shown until it is stopped`() = scenario {
        val player = puppet("Player")

        player.command("timer")
        player.expectTitleText("Go!")
        val hud = player.expectHud(TimerHud.KEY)
        expect("the timer is set to a minute") {
            if (hud.value("#TimeLabel.Seconds") != "60") fail("It is at ${hud.value("#TimeLabel.Seconds")}")
        }

        player.command("timer")
        player.expectNoHud(TimerHud.KEY)
        val stopped = player.expectNotificationText("Timer stopped")
        expect("it is a warning") { if (stopped.style != "Warning") fail("It is ${stopped.style}") }
    }

    @Scenario(ownWorld = true)
    fun `players are on each other's map until one leaves the world`() = scenario {
        val alice = puppet("Alice")
        val bob = puppet("Bob", near = alice)

        alice.expectMarker("Player-${bob.uuid}")
        bob.teleport(pos(0, 1, 0), createWorld())
        alice.expectNoMarker("Player-${bob.uuid}")
    }

    @Scenario(ownWorld = true)
    fun `the map is redrawn where a block is placed`() = scenario {
        val player = puppet("Player")
        val block = pos(2, 1, 0)
        player.expectMapUpdate(block)

        player.place("Rock_Stone_Brick", block)
        player.expectMapUpdate(block)
    }
}
