package net.civhorizons.puppet.example

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.protocol.packets.interface_.NotificationStyle
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud
import com.hypixel.hytale.server.core.permissions.provider.HytalePermissionsProvider
import com.hypixel.hytale.server.core.plugin.JavaPlugin
import com.hypixel.hytale.server.core.plugin.JavaPluginInit
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.hypixel.hytale.server.core.util.EventTitleUtil
import com.hypixel.hytale.server.core.util.NotificationUtil

/**
 * The plugin under test: `/hello` greets you, `/hello <name>` greets another player for you, and `/timer` starts and
 * stops a timer on your screen.
 */
class ExamplePlugin(init: JavaPluginInit) : JavaPlugin(init) {
    override fun setup() {
        commandRegistry.registerCommand(HelloCommand())
        commandRegistry.registerCommand(TimerCommand())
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

/**
 * `/timer`, which shows a timer with a title, or takes it away again with a notification
 */
class TimerCommand : AbstractPlayerCommand("timer", "Start or stop a timer") {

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
        val huds = store.getComponent(ref, Player.getComponentType())?.hudManager ?: return
        if (huds.getCustomHud(TimerHud.KEY) == null) {
            huds.addCustomHud(playerRef, TimerHud(playerRef))
            EventTitleUtil.showEventTitleToPlayer(playerRef, Message.raw("Go!"), Message.raw("One minute"), false)
        } else {
            huds.removeCustomHud(playerRef, TimerHud.KEY)
            NotificationUtil.sendNotification(
                playerRef.packetHandler, Message.raw("Timer stopped"), null, null, null, NotificationStyle.Warning,
                "timer",
            )
        }
    }
}

/**
 * The game's own timer, set to a minute
 */
class TimerHud(playerRef: PlayerRef) : CustomUIHud(playerRef, KEY) {

    override fun build(commandBuilder: UICommandBuilder) {
        commandBuilder.append("Hud/TimeLeft.ui")
        commandBuilder.set("#TimeLabel.Seconds", SECONDS)
    }

    companion object {
        const val KEY = "PuppetExample:Timer"
        private const val SECONDS = 60
    }
}
