package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import java.util.concurrent.TimeUnit

private const val WORLD_SECONDS = 60L

/**
 * A new flat world called [name] for scenarios to play out in. PvP is on, so puppets can hurt each other.
 */
internal fun addScenarioWorld(name: String): World =
    Universe.get().addWorld(name, "Flat", null).get(WORLD_SECONDS, TimeUnit.SECONDS)
        .also { it.worldConfig.isPvpEnabled = true }
