package net.civhorizons.puppet.player

import com.hypixel.hytale.event.EventRegistry
import com.hypixel.hytale.protocol.ProtocolSettings
import com.hypixel.hytale.server.core.auth.PlayerAuthentication
import com.hypixel.hytale.server.core.event.events.player.PlayerConnectEvent
import com.hypixel.hytale.server.core.io.ProtocolVersion
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import net.civhorizons.puppet.PuppetPlugin
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * The puppets on this server, by name.
 */
class Puppets {

    private val byName = ConcurrentHashMap<String, Puppet>()

    // Where a joining puppet goes, if not its last world
    private val joinWorlds = ConcurrentHashMap<UUID, World>()

    val all: Collection<Puppet> get() = byName.values

    operator fun get(name: String): Puppet? = byName[name.lowercase()]

    fun register(events: EventRegistry) {
        events.registerGlobal(PlayerConnectEvent::class.java) { event ->
            joinWorlds.remove(event.playerRef.uuid)?.let { event.world = it }
        }
    }

    /**
     * Connect a puppet called [name]. It joins [world], or the world it was last in.
     *
     * @param uuid the player's UUID. By default the same for the same name every time, so its groups and
     *   reinforcements carry over between runs.
     */
    fun spawn(name: String, world: World? = null, uuid: UUID = uuidFor(name)): CompletableFuture<Puppet> {
        val key = name.lowercase()
        require(name.matches(NAME)) { "Puppet names are 3 to 16 letters, digits or underscores" }
        require(!byName.containsKey(key)) { "There is already a puppet called $name" }
        require(Universe.get().getPlayer(uuid) == null) { "$name is already online" }

        val puppet = Puppet(name, uuid) { closed ->
            byName.remove(key, closed)
            closed.recordDisconnect()
            closed.shutdown()
        }
        byName[key] = puppet
        world?.let { joinWorlds[uuid] = it }

        PuppetPlugin.LOGGER.atInfo().log("Connecting puppet %s (%s)", name, uuid)
        return Universe.get()
            .addPlayer(puppet.connection, LANGUAGE, ProtocolVersion(ProtocolSettings.PROTOCOL_CRC),
                PlayerAuthentication(uuid, name), VIEW_RADIUS_CHUNKS)
            .thenApply { playerRef ->
                checkNotNull(playerRef) { "$name couldn't join" }
                puppet.playerRef = playerRef
                puppet
            }
            .whenComplete { _, error ->
                if (error != null) {
                    joinWorlds.remove(uuid)
                    puppet.connection.close()
                }
            }
    }

    /**
     * Disconnect [name] the way a leaving player does.
     */
    fun remove(name: String): Boolean {
        val puppet = byName[name.lowercase()] ?: return false
        puppet.connection.close()
        return true
    }

    fun removeAll() = byName.values.toList().forEach { it.connection.close() }

    companion object {
        private val NAME = Regex("[A-Za-z0-9_]{3,16}")
        private const val LANGUAGE = "en-US"
        private const val VIEW_RADIUS_CHUNKS = 2

        fun uuidFor(name: String): UUID =
            UUID.nameUUIDFromBytes("Puppet:${name.lowercase()}".toByteArray(StandardCharsets.UTF_8))
    }
}
