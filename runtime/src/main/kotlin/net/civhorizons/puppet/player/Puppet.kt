package net.civhorizons.puppet.player

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.math.vector.Rotation3f
import com.hypixel.hytale.protocol.BlockPosition
import com.hypixel.hytale.protocol.BlockRotation
import com.hypixel.hytale.protocol.CachedPacket
import com.hypixel.hytale.protocol.FormattedMessage
import com.hypixel.hytale.protocol.InteractionType
import com.hypixel.hytale.protocol.Position
import com.hypixel.hytale.protocol.TeleportAck
import com.hypixel.hytale.protocol.ToClientPacket
import com.hypixel.hytale.protocol.ToServerPacket
import com.hypixel.hytale.protocol.packets.interface_.ChatMessage
import com.hypixel.hytale.protocol.packets.interface_.CustomHud
import com.hypixel.hytale.protocol.packets.interface_.CustomPage
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEvent
import com.hypixel.hytale.protocol.packets.interface_.CustomPageEventType
import com.hypixel.hytale.protocol.packets.interface_.HideEventTitle
import com.hypixel.hytale.protocol.packets.interface_.Notification
import com.hypixel.hytale.protocol.packets.interface_.Page
import com.hypixel.hytale.protocol.packets.interface_.ServerMessage
import com.hypixel.hytale.protocol.packets.interface_.SetPage
import com.hypixel.hytale.protocol.packets.interface_.ShowEventTitle
import com.hypixel.hytale.protocol.packets.player.ClientMovement
import com.hypixel.hytale.protocol.packets.player.ClientReady
import com.hypixel.hytale.protocol.packets.player.ClientTeleport
import com.hypixel.hytale.protocol.packets.player.JoinWorld
import com.hypixel.hytale.protocol.packets.world.UpdateTimeSettings
import com.hypixel.hytale.protocol.packets.worldmap.ClearWorldMap
import com.hypixel.hytale.protocol.packets.worldmap.UpdateWorldMap
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType
import com.hypixel.hytale.server.core.command.system.CommandManager
import com.hypixel.hytale.server.core.entity.InteractionContext
import com.hypixel.hytale.server.core.event.events.ecs.UseBlockEvent
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.inventory.InventoryComponent
import com.hypixel.hytale.server.core.inventory.ItemStack
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent
import com.hypixel.hytale.server.core.modules.entity.damage.Damage
import com.hypixel.hytale.server.core.modules.entity.damage.DamageCause
import com.hypixel.hytale.server.core.modules.entity.damage.DamageSystems
import com.hypixel.hytale.server.core.modules.entity.teleport.Teleport
import com.hypixel.hytale.server.core.modules.interaction.BlockHarvestUtils
import com.hypixel.hytale.server.core.modules.interaction.BlockInteractionUtils
import com.hypixel.hytale.server.core.modules.interaction.BlockPlaceUtils
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection
import com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.hypixel.hytale.server.core.util.MessageUtil
import net.civhorizons.puppet.PuppetPlugin
import org.bson.BsonDocument
import org.bson.BsonString
import org.joml.Vector3d
import org.joml.Vector3i
import java.lang.foreign.MemorySegment
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * A fake player that the server treats as a real one. It behaves as a minimal client: it says it is ready when it
 * joins a world, acknowledges teleports, and sends movement, chat and page clicks as packets. Block actions run the
 * server's own break, place and use code as the player.
 *
 * What the server sends it is recorded in [events], [page], [huds] and [map] for tests to read.
 */
@Suppress("TooManyFunctions")
class Puppet internal constructor(val name: String, val uuid: UUID, private val onClosed: (Puppet) -> Unit) {

    val connection = PuppetConnection(name, ::receive) { onClosed(this) }

    // Stands in for the client's network thread: everything the puppet sends goes out from here
    private val network = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "Puppet-$name").apply { isDaemon = true }
    }

    @Volatile
    var playerRef: PlayerRef? = null
        internal set

    /**
     * Where the puppet believes it is: the last teleport it acknowledged or the last step it walked.
     */
    @Volatile
    var position = Vector3d()
        private set

    private val recorded = ArrayDeque<PuppetEvent>()

    @Volatile
    var page: PuppetPage? = null
        private set

    private val shownHuds = ConcurrentHashMap<String, PuppetHud>()

    /**
     * The custom HUDs on the puppet's screen, by key. They stay when it changes worlds: the server doesn't send them
     * again, and what a real client does then isn't known.
     */
    val huds: Map<String, PuppetHud> get() = shownHuds.toMap()

    val map = PuppetMap()

    private var walking: ScheduledFuture<*>? = null

    // Between being told to join a world and being added to it
    @Volatile
    private var joining = false

    val events: List<PuppetEvent> get() = synchronized(recorded) { recorded.toList() }

    val chat: List<PuppetEvent> get() = events.filter { it.kind == PuppetEvent.Kind.CHAT }

    fun clearEvents() = synchronized(recorded) { recorded.clear() }

    // --- What the server sends ---

    @Suppress("CyclomaticComplexMethod") // One branch per packet
    private fun receive(sent: ToClientPacket) {
        when (val packet = decode(sent)) {
            is JoinWorld -> {
                joining = true
                network.execute {
                    PuppetPlugin.LOGGER.atFine().log("Puppet %s joining a world", name)
                    send(ClientReady(true, false))
                }
            }
            // The server sends this as soon as it has added the player to the world. A ready packet that comes sooner
            // is dropped without a word, and the player is then never sent its first teleport.
            is UpdateTimeSettings -> if (joining) {
                joining = false
                network.execute { send(ClientReady(true, true)) }
            }
            is ClientTeleport -> {
                val target = packet.modelTransform.position?.let { Vector3d(it.x, it.y, it.z) } ?: position
                position = target
                val ack = ClientMovement().apply {
                    teleportAck = TeleportAck(packet.teleportId)
                    absolutePosition = Position(target.x, target.y, target.z)
                }
                network.execute { send(ack) }
            }
            is ServerMessage -> record(
                PuppetEvent.Kind.CHAT,
                packet.message.messageId,
                plain(packet.message).orEmpty(),
            )
            is Notification -> record(
                PuppetEvent(
                    System.currentTimeMillis(), PuppetEvent.Kind.NOTIFICATION, packet.message?.messageId,
                    plain(packet.message).orEmpty(), plain(packet.secondaryMessage), packet.tag, packet.style.name,
                ),
            )
            is ShowEventTitle -> record(
                PuppetEvent(
                    System.currentTimeMillis(), PuppetEvent.Kind.TITLE_SHOWN, packet.primaryTitle?.messageId,
                    plain(packet.primaryTitle).orEmpty(), plain(packet.secondaryTitle), style = packet.style.name,
                ),
            )
            is HideEventTitle -> record(PuppetEvent.Kind.TITLE_HIDDEN, null, "")
            is CustomHud -> receiveHud(packet)
            is UpdateWorldMap -> map.update(packet)
            is ClearWorldMap -> map.clear()
            // The server ignores page clicks until the client has acknowledged every page update it sent
            is CustomPage -> {
                receivePage(packet)
                acknowledgePage()
            }
            // A page change is acknowledged only when it replaced a custom page; the server rejects any other
            is SetPage -> if (page != null) {
                acknowledgePage()
                page = null
                record(PuppetEvent.Kind.PAGE_CLOSED, null, if (packet.page == Page.None) "closed" else "${packet.page}")
            }
            else -> Unit
        }
    }

    private fun acknowledgePage() =
        network.execute { send(CustomPageEvent(CustomPageEventType.Acknowledge, null)) }

    // Most packets arrive serialized, as the server caches them for every connection. Only the ones a puppet reacts
    // to are decoded; the rest, such as chunks, are skipped.
    private fun decode(packet: ToClientPacket): ToClientPacket? = when {
        packet !is CachedPacket<*> -> packet
        packet.packetType !in DECODED -> null
        else -> {
            val bytes = ByteArray(packet.computeSize())
            packet.serialize(MemorySegment.ofArray(bytes), 0)
            packet.packetType.getMethod("toObject", MemorySegment::class.java)
                .invoke(null, MemorySegment.ofArray(bytes)) as ToClientPacket
        }
    }

    private fun receivePage(packet: CustomPage) {
        val current = page
        val target = current?.takeUnless { packet.clear || it.key != packet.key } ?: PuppetPage(packet.key)
        target.apply(packet.commands)
        packet.eventBindings.orEmpty().forEach { binding ->
            binding.selector?.let { target.bind(it, binding.data ?: "{}") }
        }
        page = target
        val kind = if (packet.isInitial) PuppetEvent.Kind.PAGE_OPENED else PuppetEvent.Kind.PAGE_UPDATED
        record(kind, packet.key, target.text("#PageTitle") ?: "")
    }

    private fun receiveHud(packet: CustomHud) {
        val key = packet.hudId
        if (packet.clear) {
            // The server takes a HUD away by clearing it and putting nothing back
            if (packet.commands.isNullOrEmpty()) {
                if (shownHuds.remove(key) != null) record(PuppetEvent.Kind.HUD_REMOVED, key, "")
                return
            }
            shownHuds[key] = PuppetHud(key).also { it.apply(packet.commands) }
            record(PuppetEvent.Kind.HUD_SHOWN, key, "")
            return
        }
        val hud = shownHuds[key]
        if (hud == null) {
            // A real client can disconnect over this
            PuppetPlugin.LOGGER.atWarning()
                .log("Puppet %s was sent an update to HUD %s, which it isn't shown", name, key)
        } else {
            hud.apply(packet.commands)
        }
    }

    private fun plain(message: FormattedMessage?): String? = message?.let(MessageUtil::formatMessageToPlainString)

    private fun record(kind: PuppetEvent.Kind, key: String?, text: String) =
        record(PuppetEvent(System.currentTimeMillis(), kind, key, text))

    private fun record(event: PuppetEvent) {
        synchronized(recorded) {
            recorded.addLast(event)
            while (recorded.size > MAX_EVENTS) recorded.removeFirst()
        }
    }

    internal fun recordDisconnect() = record(PuppetEvent.Kind.DISCONNECTED, null, "disconnected")

    // --- What the puppet sends ---

    // A failure on the network thread would otherwise vanish inside the executor
    @Suppress("TooGenericExceptionCaught")
    private fun send(packet: ToServerPacket) {
        try {
            connection.send(packet)
        } catch (e: Exception) {
            PuppetPlugin.LOGGER.atWarning().withCause(e)
                .log("Puppet %s couldn't send %s", name, packet.javaClass.simpleName)
        }
    }

    /**
     * Say [text] in chat. Text starting with `/` runs as a command, as from the chat box.
     */
    fun say(text: String) = network.execute { send(ChatMessage(text)) }

    /**
     * Run [command] as this player, with or without the leading `/`.
     */
    fun command(command: String) {
        val ref = playerRef ?: return
        CommandManager.get().handleCommand(ref, command.removePrefix("/"))
    }

    /**
     * Click the element at [selector] on the open page, sending its bound event. [value] fills any captured UI
     * value, such as the text of a field or the state of a checkbox.
     *
     * @return false if the page binds nothing to [selector]
     */
    fun click(selector: String, value: String? = null): Boolean {
        val binding = page?.bindings?.get(selector) ?: return false
        val data = BsonDocument.parse(binding)
        // Captured values are written as selectors for the client to fill in
        data.keys.filter { it.startsWith("@") }.forEach { key -> data[key] = BsonString(value ?: "") }
        network.execute { send(CustomPageEvent(CustomPageEventType.Data, data.toJson())) }
        return true
    }

    /**
     * Close the open page, as pressing Escape does.
     */
    fun closePage() = network.execute { send(CustomPageEvent(CustomPageEventType.Dismiss, null)) }

    /**
     * Teleport to [x], [y], [z], in [world] or the current one. Completes once the puppet has acknowledged it.
     */
    fun teleport(x: Double, y: Double, z: Double, world: World? = null): CompletableFuture<Unit> {
        stopWalking()
        val target = Vector3d(x, y, z)
        return onWorld { ref, store ->
            store.addComponent(ref, Teleport.getComponentType(), Teleport.createForPlayer(world, target, Rotation3f()))
        }.thenCompose { waitUntil { position.distance(target) < ARRIVED } }
    }

    /**
     * Walk in a straight line to [x], [y], [z] at [speed] blocks per second, sending movement as a client does.
     */
    fun walkTo(x: Double, y: Double, z: Double, speed: Double = WALK_SPEED): CompletableFuture<Unit> {
        stopWalking()
        val target = Vector3d(x, y, z)
        val arrived = CompletableFuture<Unit>()
        val step = speed * STEP_MS / MILLIS_PER_SECOND
        walking = network.scheduleAtFixedRate({
            val from = position
            val remaining = from.distance(target)
            val next = if (remaining <= step) Vector3d(target) else Vector3d(from).lerp(target, step / remaining)
            position = next
            send(ClientMovement().apply { absolutePosition = Position(next.x, next.y, next.z) })
            if (remaining <= step) {
                arrived.complete(Unit)
                stopWalking()
            }
        }, 0, STEP_MS, TimeUnit.MILLISECONDS)
        return arrived
    }

    fun stopWalking() {
        walking?.cancel(false)
        walking = null
    }

    /**
     * Break the block at [x], [y], [z] in one go, as in creative. Fires the same break event as a player does.
     */
    fun breakBlock(x: Int, y: Int, z: Int): CompletableFuture<Unit> = onWorld { ref, store ->
        val grid = store.externalData.world.chunkStore
        val section = grid.getChunkSectionReferenceAtBlock(x, y, z) ?: return@onWorld
        BlockHarvestUtils.performBlockBreak(ref, null, Vector3i(x, y, z), section, store, grid.store)
    }

    /**
     * Hit the block at [x], [y], [z] once with the held item, or an empty hand, as in survival.
     *
     * @return true if this hit broke it
     */
    fun hitBlock(x: Int, y: Int, z: Int): CompletableFuture<Boolean> = onWorld { ref, store ->
        val grid = store.externalData.world.chunkStore
        val section = grid.getChunkSectionReferenceAtBlock(x, y, z) ?: return@onWorld false
        val held = InventoryComponent.getItemInHand(store, ref)?.takeUnless { it.isEmpty }
        BlockHarvestUtils.performBlockDamage(
            ref, ref, Vector3i(x, y, z), held, null, null, false, 1f, 0, false, section, store, grid.store,
        )
    }

    /**
     * Place [itemId] at [x], [y], [z] from a hotbar slot: the active one if it is empty, or else the first empty one.
     * The slot holds the block only while placing; whatever was there before is put back afterwards.
     */
    fun placeBlock(itemId: String, x: Int, y: Int, z: Int): CompletableFuture<Unit> = onWorld { ref, store ->
        val hotbar = store.getComponent(ref, InventoryComponent.Hotbar.getComponentType()) ?: return@onWorld
        val active = hotbar.activeSlot.toInt().takeIf { it >= 0 } ?: 0
        val isFree = { slot: Int -> hotbar.inventory.getItemStack(slot.toShort()).let { it == null || it.isEmpty } }
        val slot = active.takeIf(isFree) ?: (0 until hotbar.inventory.capacity).firstOrNull(isFree) ?: active
        val previous = hotbar.inventory.getItemStack(slot.toShort())
        val stack = ItemStack(itemId, 1)
        hotbar.inventory.setItemStackForSlot(slot.toShort(), stack)
        try {
            val grid = store.externalData.world.chunkStore
            val section = grid.getChunkSectionReferenceAtBlock(x, y, z) ?: return@onWorld
            BlockPlaceUtils.placeBlock(
                ref, stack, itemId, hotbar.inventory, Vector3i(0, 1, 0), Vector3i(x, y, z), BlockRotation(),
                slot.toByte(), true, section, grid.store, store, false, false, false,
            )
        } finally {
            hotbar.inventory.setItemStackForSlot(slot.toShort(), previous)
        }
    }

    /**
     * Hold [quantity] of [itemId] in the active hotbar slot, replacing what was there. Null empties the hand.
     */
    fun hold(itemId: String?, quantity: Int = 1): CompletableFuture<Unit> = onWorld { ref, store ->
        val hotbar = store.getComponent(ref, InventoryComponent.Hotbar.getComponentType()) ?: return@onWorld
        val slot = hotbar.activeSlot.takeIf { it >= 0 } ?: 0
        hotbar.inventory.setItemStackForSlot(slot.toShort(), itemId?.let { ItemStack(it, quantity) })
    }

    /**
     * How many of [itemId] the puppet carries, in every part of its inventory.
     */
    fun count(itemId: String): CompletableFuture<Int> = onWorld { ref, store ->
        var total = 0
        InventoryComponent.getCombined(store, ref, *InventoryComponent.EVERYTHING).forEach { _, stack ->
            if (stack != null && !stack.isEmpty && stack.itemId == itemId) total += stack.quantity
        }
        total
    }

    /**
     * Empty every part of the puppet's inventory.
     */
    fun clearInventory(): CompletableFuture<Unit> = onWorld { ref, store ->
        InventoryComponent.getCombined(store, ref, *InventoryComponent.EVERYTHING).clear()
        Unit
    }

    /**
     * Hurt [target] by [amount] as this puppet, as a melee hit does. Enough damage kills it, crediting this puppet.
     */
    fun attack(target: Puppet, amount: Float): CompletableFuture<Unit> {
        val attacker = checkNotNull(playerRef?.reference?.takeIf { it.isValid }) { "$name isn't in a world" }
        val cause = checkNotNull(DamageCause.PHYSICAL) { "Damage causes aren't loaded" }
        return target.onWorld { ref, store ->
            DamageSystems.executeDamage(ref, store, Damage(Damage.EntitySource(attacker), cause, amount))
        }
    }

    /**
     * Use the block at [x], [y], [z], as pressing the use key while looking at it: the use events fire, and unless
     * one is cancelled the block's own use interaction runs, such as opening a chest.
     *
     * A real client runs the first step of a use itself, so the server can't run it for a puppet. This does what
     * that step does on the server.
     *
     * @return false if the block has nothing to use, or the use was cancelled
     */
    fun useBlock(x: Int, y: Int, z: Int): CompletableFuture<Boolean> = onWorld { ref, store ->
        val grid = store.externalData.world.chunkStore
        val target = Vector3i(x, y, z)
        val blockType = blockTypeAt(grid, target)
        val rootId = blockType?.interactions?.get(InteractionType.Use)
        val manager = store.getComponent(ref, InteractionModule.get().interactionManagerComponent)
        if (blockType == null || rootId == null || manager == null) return@onWorld false

        val context = InteractionContext.forInteraction(manager, ref, InteractionType.Use, store)
        val pre = UseBlockEvent.Pre(grid, InteractionType.Use, context, target, blockType)
        store.invoke(ref, pre)
        if (pre.isCancelled) return@onWorld false
        BlockInteractionUtils.runRootInteractionOnBlock(ref, store, rootId, BlockPosition(x, y, z), null)
        store.invoke(ref, UseBlockEvent.Post(grid, InteractionType.Use, context, target, blockType))
        true
    }

    /**
     * Give the puppet [quantity] of [itemId].
     */
    fun give(itemId: String, quantity: Int = 1): CompletableFuture<Unit> = onWorld { ref, store ->
        Player.giveItem(ItemStack(itemId, quantity), ref, store)
    }

    /**
     * Where the server has the puppet, read on its world thread.
     */
    fun serverPosition(): CompletableFuture<Vector3d> = onWorld { ref, store ->
        Vector3d(store.getComponent(ref, TransformComponent.getComponentType())!!.position)
    }

    fun world(): World? = playerRef?.reference?.takeIf { it.isValid }?.store?.externalData?.world

    /**
     * Run [block] on the puppet's world thread with its entity.
     */
    fun <T> onWorld(block: (Ref<EntityStore>, Store<EntityStore>) -> T): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        val ref = playerRef?.reference?.takeIf { it.isValid }
        if (ref == null) {
            future.completeExceptionally(IllegalStateException("$name isn't in a world"))
            return future
        }
        ref.store.externalData.world.execute {
            runCatching {
                check(ref.isValid) { "$name left its world" }
                block(ref, ref.store)
            }.fold(future::complete, future::completeExceptionally)
        }
        return future
    }

    private fun waitUntil(condition: () -> Boolean): CompletableFuture<Unit> {
        val done = CompletableFuture<Unit>()
        val check = network.scheduleAtFixedRate({
            if (condition()) done.complete(Unit)
        }, 0, STEP_MS, TimeUnit.MILLISECONDS)
        done.whenComplete { _, _ -> check.cancel(false) }
        return done.orTimeout(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    internal fun shutdown() {
        stopWalking()
        network.shutdownNow()
    }

    private fun Vector3d.distance(other: Vector3d): Double {
        val dx = x - other.x
        val dy = y - other.y
        val dz = z - other.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private companion object {
        val DECODED: Set<Class<*>> = setOf(
            JoinWorld::class.java,
            UpdateTimeSettings::class.java,
            ClientTeleport::class.java,
            ServerMessage::class.java,
            CustomPage::class.java,
            SetPage::class.java,
            Notification::class.java,
            ShowEventTitle::class.java,
            HideEventTitle::class.java,
            CustomHud::class.java,
            UpdateWorldMap::class.java,
            ClearWorldMap::class.java,
        )
        const val MAX_EVENTS = 500
        const val STEP_MS = 50L
        const val MILLIS_PER_SECOND = 1000.0
        const val WALK_SPEED = 4.3
        const val ARRIVED = 0.5
        const val WAIT_SECONDS = 10L
    }
}

/**
 * The block type at [at] in [grid], or null if its chunk isn't loaded. Call on the world thread.
 */
fun blockTypeAt(grid: ChunkGrid, at: Vector3i): BlockType? =
    grid.getChunkSectionReferenceAtBlock(at.x, at.y, at.z)
        ?.takeIf { it.isValid }
        ?.let { grid.store.getComponent(it, BlockSection.getComponentType()) }
        ?.let { BlockType.getAssetMap().getAsset(it.get(at.x, at.y, at.z)) }
