package net.civhorizons.puppet.example

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand
import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore

/**
 * The plugin under test: `/hello` greets you, and `/hello <name>` greets another player for you.
 */
class ExamplePlugin(init: JavaPluginInit) : JavaPlugin(init) {
    override fun setup() {
        commandRegistry.registerCommand(HelloCommand())
    }
}

class HelloCommand : AbstractPlayerCommand("hello", "Greet another player") {

    private val nameArg = withRequiredArg("name", "Who to greet", ArgTypes.STRING)

    init {
        // Commands are for operators unless they say otherwise, and puppets aren't operators
        setPermissionGroups(HytalePermissionsProvider.GROUP_ADVENTURER)
        addUsageVariant(HelloYourself())
    }

    override fun execute(
        context: CommandContext,
        store: Store<EntityStore>,
        ref: Ref<EntityStore>,
        playerRef: PlayerRef,
        world: World,
    ) {
        val name = nameArg.get(context)
        val target = Universe.get().players.firstOrNull { it.username.equals(name, ignoreCase = true) }
        if (target == null) {
            playerRef.sendMessage(Message.raw("Nobody called $name is online"))
        } else {
            target.sendMessage(Message.raw("${playerRef.username} says hello!"))
        }
    }

    /**
     * `/hello` with nothing after it
     */
    private class HelloYourself : AbstractPlayerCommand("Say hello") {

        init {
            setPermissionGroups(HytalePermissionsProvider.GROUP_ADVENTURER)
        }

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            playerRef.sendMessage(Message.raw("Hello, ${playerRef.username}!"))
        }
    }
}
