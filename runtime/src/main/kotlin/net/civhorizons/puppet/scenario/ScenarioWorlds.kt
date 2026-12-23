package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.worldgen.provider.FlatWorldGenProvider
import java.util.concurrent.TimeUnit

private const val WORLD_SECONDS = 60L

/**
 * A new flat world called [name] for scenarios to play out in. PvP is on, so puppets can hurt each other.
 *
 * It is marked as temporary, so one left behind by a crash is deleted when the server next starts.
 */
internal fun addScenarioWorld(name: String): World {
    val universe = Universe.get()
    val path = universe.validateWorldPath(name)
    return universe.worldConfigProvider.load(path, name)
        .thenCompose { config ->
            config.worldGenProvider = FlatWorldGenProvider()
            config.isPvpEnabled = true
            config.isDeleteOnUniverseStart = true
            universe.makeWorld(name, path, config)
        }
        .get(WORLD_SECONDS, TimeUnit.SECONDS)
}
