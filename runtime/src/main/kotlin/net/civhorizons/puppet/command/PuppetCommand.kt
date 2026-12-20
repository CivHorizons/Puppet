package net.civhorizons.puppet.command

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.hypixel.hytale.server.core.util.TargetUtil
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.ui.PuppetControlPage
import java.util.concurrent.CompletableFuture

/**
 * `/puppet`: spawn and drive puppet players by hand. On its own it opens the Puppets page; the subcommands do the
 * same from chat. Operators only, as every command is by default.
 *
 * Block actions act on the block you are looking at; `here` means your position.
 */
class PuppetCommand(private val puppets: Puppets) :
    AbstractPlayerCommand("puppet", "Spawn and control puppet players") {

    init {
        addSubCommand(Spawn(puppets))
        addSubCommand(Remove(puppets))
        addSubCommand(ListPuppets(puppets))
        addSubCommand(Move("tp", "Teleport a puppet to you", puppets, walk = false))
        addSubCommand(Move("walk", "Make a puppet walk to you", puppets, walk = true))
        addSubCommand(Act("do", "Run a command as a puppet", puppets) { puppet, text, _ -> puppet.command(text) })
        addSubCommand(Act("say", "Chat as a puppet", puppets) { puppet, text, _ -> puppet.say(text) })
        addSubCommand(BlockAct("break", "A puppet breaks the block you look at", puppets) { p, b, _ ->
            p.breakBlock(b.x, b.y, b.z)
        })
        addSubCommand(BlockAct("hit", "A puppet hits the block you look at once", puppets) { p, b, _ ->
            p.hitBlock(b.x, b.y, b.z).thenApply { }
        })
        addSubCommand(BlockAct("use", "A puppet uses the block you look at", puppets) { p, b, _ ->
            p.useBlock(b.x, b.y, b.z).thenApply { }
        })
        addSubCommand(BlockAct("place", "A puppet places an item on the block you look at", puppets) { p, b, item ->
            p.placeBlock(item ?: "Rock_Stone_Brick", b.x, b.y + 1, b.z)
        })
        addSubCommand(Chat(puppets))
    }

    override fun execute(
        context: CommandContext,
        store: Store<EntityStore>,
        ref: Ref<EntityStore>,
        playerRef: PlayerRef,
        world: World,
    ) {
        store.getComponent(ref, Player.getComponentType())?.pageManager
            ?.openCustomPage(ref, store, PuppetControlPage(playerRef, puppets))
    }

    private companion object {
        const val REACH = 8.0
        const val CHAT_LINES = 10
    }

    private class Spawn(private val puppets: Puppets) : AbstractPlayerCommand("spawn", "Spawn a puppet next to you") {
        private val nameArg = withRequiredArg("name", "The puppet's name", ArgTypes.STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val name = nameArg.get(context)
            val at = store.getComponent(ref, TransformComponent.getComponentType())!!.position
            val (x, y, z) = Triple(at.x, at.y, at.z)
            runCatching { puppets.spawn(name, world) }
                .fold(
                    { joining ->
                        joining.thenCompose { it.teleport(x, y, z, world) }
                            .report(playerRef, "$name joined")
                    },
                    { playerRef.sendMessage(Message.raw(it.message ?: "Couldn't spawn $name")) },
                )
        }
    }

    private class Remove(private val puppets: Puppets) :
        AbstractPlayerCommand("remove", "Disconnect a puppet, or all") {
        private val nameArg = withRequiredArg("name", "The puppet's name, or all", ArgTypes.STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val name = nameArg.get(context)
            val text = when {
                name.equals("all", ignoreCase = true) -> puppets.removeAll().let { "Removed every puppet" }
                puppets.remove(name) -> "Removed $name"
                else -> "No puppet called $name"
            }
            playerRef.sendMessage(Message.raw(text))
        }
    }

    private class ListPuppets(private val puppets: Puppets) : AbstractPlayerCommand("list", "List the puppets") {
        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val names = puppets.all.joinToString { it.name }.ifEmpty { "none" }
            playerRef.sendMessage(Message.raw("Puppets: $names"))
        }
    }

    private class Move(name: String, description: String, private val puppets: Puppets, private val walk: Boolean) :
        AbstractPlayerCommand(name, description) {
        private val nameArg = withRequiredArg("name", "The puppet's name", ArgTypes.STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val puppet = puppets.find(nameArg.get(context), playerRef) ?: return
            val at = store.getComponent(ref, TransformComponent.getComponentType())!!.position
            val moving = if (walk) puppet.walkTo(at.x, at.y, at.z) else puppet.teleport(at.x, at.y, at.z, world)
            moving.report(playerRef, "${puppet.name} arrived")
        }
    }

    private class Act(
        name: String,
        description: String,
        private val puppets: Puppets,
        private val action: (Puppet, String, PlayerRef) -> Unit,
    ) : AbstractPlayerCommand(name, description) {
        private val nameArg = withRequiredArg("name", "The puppet's name", ArgTypes.STRING)
        private val textArg = withRequiredArg("text", "What to send", ArgTypes.GREEDY_STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val puppet = puppets.find(nameArg.get(context), playerRef) ?: return
            action(puppet, textArg.get(context), playerRef)
        }
    }

    private class BlockAct(
        name: String,
        description: String,
        private val puppets: Puppets,
        private val action: (Puppet, org.joml.Vector3i, String?) -> CompletableFuture<Unit>,
    ) : AbstractPlayerCommand(name, description) {
        private val nameArg = withRequiredArg("name", "The puppet's name", ArgTypes.STRING)
        private val itemArg = withOptionalArg("item", "An item id, for place", ArgTypes.STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val puppet = puppets.find(nameArg.get(context), playerRef) ?: return
            val block = TargetUtil.getTargetBlock(ref, REACH, store)
            if (block == null) {
                playerRef.sendMessage(Message.raw("Look at a block first"))
                return
            }
            action(puppet, block, itemArg.get(context)).report(playerRef, "Done")
        }
    }

    private class Chat(private val puppets: Puppets) : AbstractPlayerCommand("chat", "Show what a puppet was sent") {
        private val nameArg = withRequiredArg("name", "The puppet's name", ArgTypes.STRING)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val puppet = puppets.find(nameArg.get(context), playerRef) ?: return
            val lines = puppet.events.takeLast(CHAT_LINES)
            if (lines.isEmpty()) playerRef.sendMessage(Message.raw("${puppet.name} was sent nothing"))
            lines.forEach { playerRef.sendMessage(Message.raw("[${puppet.name}] $it")) }
        }
    }
}

private fun Puppets.find(name: String, playerRef: PlayerRef): Puppet? =
    this[name] ?: null.also { playerRef.sendMessage(Message.raw("No puppet called $name")) }

private fun <T> CompletableFuture<T>.report(playerRef: PlayerRef, done: String) {
    whenComplete { _, error ->
        val cause = (error as? java.util.concurrent.CompletionException)?.cause ?: error
        playerRef.sendMessage(Message.raw(if (cause == null) done else "Failed: ${cause.message}"))
    }
}
