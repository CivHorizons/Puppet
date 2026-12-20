package net.civhorizons.puppet.ui

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime
import com.hypixel.hytale.server.core.HytaleServer
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import com.hypixel.hytale.server.core.util.TargetUtil
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.PuppetEvent
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.ui.PuppetPageEvent.Companion.bindAction
import org.joml.Vector3i
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The `/puppet` page: spawn and remove puppets, and drive the selected one. It shows what the selected puppet was
 * sent, and keeps that and every puppet's position up to date while it is open.
 *
 * Block actions act on the block the viewer is looking at; moves go to the viewer's position.
 */
@Suppress("TooManyFunctions")
class PuppetControlPage(playerRef: PlayerRef, private val puppets: Puppets) :
    InteractiveCustomUIPage<PuppetPageEvent>(playerRef, CustomPageLifetime.CanDismiss, PuppetPageEvent.CODEC) {

    private var selected: String? = null
    private var status: String? = null

    // Kept so a rebuild doesn't empty the fields; the spawn field starts empty each time
    private var commandText = ""
    private var sayText = ""
    private var itemText = ""

    // What the page shows, to tell when it needs an update
    private var shownPuppets: List<String> = emptyList()
    private var shownEvent: PuppetEvent? = null
    private val shownText = HashMap<String, String>()

    private var ticker: ScheduledFuture<*>? = null

    override fun build(
        ref: Ref<EntityStore>,
        commands: UICommandBuilder,
        events: UIEventBuilder,
        store: Store<EntityStore>,
    ) {
        shownText.clear()
        commands.append(PAGE)
        commands.set("#PageTitle.Text", "Puppets")
        renderStatus(commands)

        val all = sortedPuppets()
        val current = all.find { it.name.equals(selected, ignoreCase = true) } ?: all.firstOrNull()
        selected = current?.name
        shownPuppets = all.map { it.name }

        buildSidebar(all, current, commands, events)
        buildSelected(current, commands, events)
        startTicking()
    }

    private fun buildSidebar(
        all: List<Puppet>,
        current: Puppet?,
        commands: UICommandBuilder,
        events: UIEventBuilder,
    ) {
        commands.set("#SidebarHeader.Text", "Puppets")
        commands.set("#NoPuppets.Visible", all.isEmpty())
        commands.set("#NoPuppets.Text", "None yet. Spawn one below.")
        all.forEachIndexed { i, puppet ->
            val row = "#PuppetList[$i]"
            commands.append("#PuppetList", PUPPET_ROW)
            commands.set("$row #Name.Text", puppet.name)
            commands.setText("$row #Detail.Text", shortWhere(puppet))
            commands.set("$row #Marker.Visible", puppet == current)
            events.bindAction("$row #Button", SELECT, puppet.name)
        }

        commands.set("#SpawnInput.PlaceholderText", "Name, 3 to 16 letters, digits or _")
        commands.set("#SpawnButton.Text", "Spawn here")
        events.bindAction("#SpawnButton", SPAWN, capture = "#SpawnInput.Value")
        commands.set("#RemoveAllButton.Text", "Remove all")
        commands.set("#RemoveAllButton.Disabled", all.isEmpty())
        events.bindAction("#RemoveAllButton", REMOVE_ALL)
    }

    private fun buildSelected(current: Puppet?, commands: UICommandBuilder, events: UIEventBuilder) {
        commands.set("#Hint.Visible", current == null)
        commands.set("#Hint.Text", "Spawn a puppet to control it here.")
        commands.set("#Selected.Visible", current != null)
        if (current == null) {
            shownEvent = null
            return
        }
        val name = current.name

        commands.set("#PuppetName.Text", name)
        commands.setText("#PuppetWhere.Text", where(current))

        commands.set("#TeleportButton.Text", "Teleport to me")
        events.bindAction("#TeleportButton", TELEPORT, name)
        commands.set("#WalkButton.Text", "Walk to me")
        events.bindAction("#WalkButton", WALK, name)
        commands.set("#RemoveButton.Text", "Remove")
        events.bindAction("#RemoveButton", REMOVE, name)

        commands.set("#CommandInput.PlaceholderText", "A command, such as help")
        commands.set("#CommandInput.Value", commandText)
        commands.set("#CommandButton.Text", "Run")
        events.bindAction("#CommandButton", COMMAND, name, "#CommandInput.Value")

        commands.set("#SayInput.PlaceholderText", "Chat as $name")
        commands.set("#SayInput.Value", sayText)
        commands.set("#SayButton.Text", "Say")
        events.bindAction("#SayButton", SAY, name, "#SayInput.Value")

        commands.set("#BlockHeader.Text", "The block you look at")
        commands.set("#BreakButton.Text", "Break")
        events.bindAction("#BreakButton", BREAK, name)
        commands.set("#HitButton.Text", "Hit")
        events.bindAction("#HitButton", HIT, name)
        commands.set("#UseButton.Text", "Use")
        events.bindAction("#UseButton", USE, name)
        commands.set("#ItemInput.PlaceholderText", DEFAULT_ITEM)
        commands.set("#ItemInput.Value", itemText)
        commands.set("#PlaceButton.Text", "Place on it")
        events.bindAction("#PlaceButton", PLACE, name, "#ItemInput.Value")

        commands.set("#EventsHeader.Text", "What $name was sent")
        commands.set("#ClearButton.Text", "Clear")
        events.bindAction("#ClearButton", CLEAR, name)
        buildEvents(current, commands)
    }

    // Rows have no bindings, so updates can rebuild the list without a full rebuild
    private fun buildEvents(puppet: Puppet, commands: UICommandBuilder) {
        val recorded = puppet.events
        shownEvent = recorded.lastOrNull()
        commands.clear("#EventList")
        commands.set("#NoEvents.Visible", recorded.isEmpty())
        commands.set("#NoEvents.Text", "Nothing yet")
        recorded.asReversed().take(MAX_ROWS).forEachIndexed { i, event ->
            val row = "#EventList[$i]"
            commands.append("#EventList", EVENT_ROW)
            commands.set("$row #Time.Text", TIME_FORMAT.format(Instant.ofEpochMilli(event.at)))
            commands.set("$row #Kind.Text", event.kind.name.lowercase().replace('_', ' '))
            commands.set("$row #Text.Text", describe(event))
        }
    }

    // A failed action must never break the page. Log it and say so.
    @Suppress("TooGenericExceptionCaught")
    override fun handleDataEvent(ref: Ref<EntityStore>, store: Store<EntityStore>, data: PuppetPageEvent) {
        try {
            handle(ref, store, data)
        } catch (e: Exception) {
            PuppetPlugin.LOGGER.atSevere().withCause(e).log("Error handling puppet page action %s", data.action)
            refresh("Failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    private fun handle(ref: Ref<EntityStore>, store: Store<EntityStore>, data: PuppetPageEvent) {
        when (data.action) {
            SELECT -> {
                selected = data.target
                return refresh(null)
            }
            SPAWN -> return spawn(ref, store, data.value.orEmpty().trim())
            REMOVE_ALL -> {
                puppets.removeAll()
                return refresh("Removed every puppet")
            }
        }

        val puppet = data.target?.let { puppets[it] } ?: return refresh("That puppet has gone")
        val name = puppet.name
        when (data.action) {
            REMOVE -> {
                puppets.remove(name)
                refresh("Removed $name")
            }
            TELEPORT, WALK -> {
                val at = store.getComponent(ref, TransformComponent.getComponentType())!!.position
                val world = store.externalData.world
                val moving = if (data.action == WALK) {
                    puppet.walkTo(at.x, at.y, at.z)
                } else {
                    puppet.teleport(at.x, at.y, at.z, world)
                }
                report(moving, "$name is on the way", "$name arrived")
            }
            COMMAND -> {
                commandText = data.value.orEmpty().trim()
                if (commandText.isEmpty()) return refresh("Type a command first")
                puppet.command(commandText)
                showStatus("$name ran /${commandText.removePrefix("/")}")
            }
            SAY -> {
                sayText = data.value.orEmpty()
                if (sayText.isBlank()) return refresh("Type something to say first")
                puppet.say(sayText)
                showStatus("$name said it")
            }
            BREAK, HIT, USE, PLACE -> blockAction(ref, store, puppet, data)
            CLEAR -> {
                puppet.clearEvents()
                refresh(null)
            }
        }
    }

    private fun spawn(ref: Ref<EntityStore>, store: Store<EntityStore>, name: String) {
        if (name.isEmpty()) return refresh("Type a name first")
        val at = store.getComponent(ref, TransformComponent.getComponentType())!!.position
        val (x, y, z) = Triple(at.x, at.y, at.z)
        val world = store.externalData.world
        val joining = try {
            puppets.spawn(name, world)
        } catch (e: IllegalArgumentException) {
            return refresh(e.message)
        }
        selected = name
        report(joining.thenCompose { it.teleport(x, y, z, world) }, "$name is joining", "$name joined")
    }

    private fun blockAction(ref: Ref<EntityStore>, store: Store<EntityStore>, puppet: Puppet, data: PuppetPageEvent) {
        val block: Vector3i = TargetUtil.getTargetBlock(ref, REACH, store)
            ?: return showStatus("Look at a block first. Close this page, aim, and open it again.")
        val (x, y, z) = Triple(block.x, block.y, block.z)
        val name = puppet.name
        val done: CompletableFuture<*> = when (data.action) {
            BREAK -> puppet.breakBlock(x, y, z)
            HIT -> puppet.hitBlock(x, y, z)
            USE -> puppet.useBlock(x, y, z)
            else -> {
                itemText = data.value.orEmpty().trim()
                puppet.placeBlock(itemText.ifEmpty { DEFAULT_ITEM }, x, y + 1, z)
            }
        }
        val verb = data.action.lowercase()
        report(done, "$name: $verb at $x, $y, $z...", "$name: $verb at $x, $y, $z done")
    }

    override fun onDismiss(ref: Ref<EntityStore>, store: Store<EntityStore>) {
        stopTicking()
        super.onDismiss(ref, store)
    }

    // --- Keeping it up to date ---

    private fun startTicking() {
        if (ticker != null) return
        ticker = HytaleServer.get().taskScheduler.scheduleAtFixedRate(
            { onViewerThread(::tick) },
            TICK_MS,
            TICK_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun stopTicking() {
        ticker?.cancel(false)
        ticker = null
    }

    // A rebuild only when the puppets change, so text being typed survives the rest. Nothing is sent when nothing
    // changed.
    private fun tick() {
        val all = sortedPuppets()
        if (all.map { it.name } != shownPuppets) return rebuild()

        val commands = UICommandBuilder()
        var changed = false
        all.forEachIndexed { i, puppet ->
            changed = commands.setText("#PuppetList[$i] #Detail.Text", shortWhere(puppet)) || changed
        }
        val current = all.find { it.name == selected }
        if (current != null) {
            changed = commands.setText("#PuppetWhere.Text", where(current)) || changed
            if (current.events.lastOrNull() !== shownEvent) {
                buildEvents(current, commands)
                changed = true
            }
        }
        if (changed) sendUpdate(commands, false)
    }

    /**
     * Set [selector] to [text] unless the page already shows it.
     *
     * @return whether it was set
     */
    private fun UICommandBuilder.setText(selector: String, text: String): Boolean {
        if (shownText.put(selector, text) == text) return false
        set(selector, text)
        return true
    }

    /**
     * Run [block] on the viewer's world thread, while this page is still the one they have open.
     */
    private fun onViewerThread(block: () -> Unit) {
        val ref = playerRef.reference?.takeIf { it.isValid } ?: return stopTicking()
        ref.store.externalData.world.execute {
            if (!ref.isValid) return@execute stopTicking()
            val open = ref.store.getComponent(ref, Player.getComponentType())?.pageManager?.customPage === this
            if (open) block() else stopTicking()
        }
    }

    private fun report(future: CompletableFuture<*>, started: String, done: String) {
        showStatus(started)
        future.whenComplete { _, error ->
            val cause = (error as? CompletionException)?.cause ?: error
            onViewerThread { showStatus(if (cause == null) done else "Failed: ${cause.message}") }
        }
    }

    // --- Status ---

    private fun refresh(message: String?) {
        status = message
        rebuild()
    }

    // Changes only the status line, so the fields keep what was typed
    private fun showStatus(message: String) {
        status = message
        val commands = UICommandBuilder()
        renderStatus(commands)
        sendUpdate(commands, false)
    }

    private fun renderStatus(commands: UICommandBuilder) {
        val message = status
        commands.set("#Status.Visible", message != null)
        if (message != null) commands.set("#Status.Text", message)
    }

    // --- Text ---

    private fun sortedPuppets(): List<Puppet> = puppets.all.sortedBy { it.name.lowercase() }

    private fun where(puppet: Puppet): String {
        val world = puppet.world() ?: return "Not in a world"
        val at = puppet.position
        return "In ${world.name} at %.1f, %.1f, %.1f".format(at.x, at.y, at.z)
    }

    private fun shortWhere(puppet: Puppet): String {
        val world = puppet.world() ?: return "not in a world"
        val at = puppet.position
        return "${world.name} %d, %d, %d".format(at.x.toInt(), at.y.toInt(), at.z.toInt())
    }

    private fun describe(event: PuppetEvent): String = when (event.kind) {
        PuppetEvent.Kind.CHAT, PuppetEvent.Kind.DISCONNECTED -> event.text
        else -> listOfNotNull(event.key?.substringAfterLast('.'), event.text.ifBlank { null }).joinToString(": ")
    }

    private companion object {
        const val PAGE = "Pages/Puppet/PuppetPage.ui"
        const val PUPPET_ROW = "Pages/Puppet/PuppetRow.ui"
        const val EVENT_ROW = "Pages/Puppet/EventRow.ui"

        const val SELECT = "Select"
        const val SPAWN = "Spawn"
        const val REMOVE_ALL = "RemoveAll"
        const val REMOVE = "Remove"
        const val TELEPORT = "Teleport"
        const val WALK = "Walk"
        const val COMMAND = "Command"
        const val SAY = "Say"
        const val BREAK = "Break"
        const val HIT = "Hit"
        const val USE = "Use"
        const val PLACE = "Place"
        const val CLEAR = "Clear"

        const val DEFAULT_ITEM = "Rock_Stone_Brick"
        const val REACH = 8.0
        const val MAX_ROWS = 100
        const val TICK_MS = 1000L

        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
