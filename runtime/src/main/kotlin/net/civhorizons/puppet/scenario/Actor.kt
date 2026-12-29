package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.PuppetEvent
import net.civhorizons.puppet.player.PuppetMarker
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A puppet in a scenario, and the steps it can take. Every step blocks until done and is recorded in the scenario's
 * steps.
 */
@Suppress("TooManyFunctions")
class Actor internal constructor(
    private val scenario: PuppetScenarioContext,
    puppet: Puppet,
    internal val joinedAt: Pos,
) {
    /**
     * The puppet behind this actor. It changes when the actor [rejoin]s.
     */
    @Volatile
    var puppet: Puppet = puppet
        private set

    val name: String get() = puppet.name

    val uuid: UUID get() = puppet.uuid

    /**
     * The player the server knows this puppet as.
     */
    val playerRef: PlayerRef get() = checkNotNull(puppet.playerRef) { "$name isn't online" }

    /**
     * The page the puppet has open, read as it changes.
     */
    val page: PageView = PageView(this, scenario)

    val events: List<PuppetEvent> get() = puppet.events

    val chat: List<PuppetEvent> get() = puppet.chat

    val notifications: List<PuppetEvent> get() = events.filter { it.kind == PuppetEvent.Kind.NOTIFICATION }

    /**
     * The markers on the puppet's map and compass, by id. Another player's is `Player-<uuid>`.
     */
    val markers: Map<String, PuppetMarker> get() = puppet.map.markers

    // --- Blocks ---

    /**
     * Place [itemId] at [at]. Fails unless the block is there afterwards.
     */
    fun place(itemId: String, at: Pos) = scenario.action("$name places $itemId at $at") {
        placeAndCheck(itemId, at).also { placed -> check(placed) { "Expected $itemId at $at but found ${idAt(at)}" } }
        Unit
    }

    /**
     * Try to place [itemId] at [at], which may be refused.
     *
     * @return whether the block is there afterwards
     */
    fun tryPlace(itemId: String, at: Pos): Boolean =
        scenario.action("$name tries to place $itemId at $at") { placeAndCheck(itemId, at) }

    /**
     * Use the block at [at], as pressing the use key on it does.
     *
     * @return false if the use was refused
     */
    fun use(at: Pos): Boolean = scenario.action("$name uses $at") {
        val target = scenario.at(at)
        with(scenario) { puppet.useBlock(target.x, target.y, target.z).await() }
    }

    fun breakBlock(at: Pos) = scenario.action("$name breaks $at") {
        val target = scenario.at(at)
        with(scenario) { puppet.breakBlock(target.x, target.y, target.z).await() }
    }

    /**
     * Hit the block at [at] once with what the puppet holds.
     *
     * @return true if the hit broke the block
     */
    fun hit(at: Pos): Boolean = scenario.action("$name hits $at") {
        val target = scenario.at(at)
        with(scenario) { puppet.hitBlock(target.x, target.y, target.z).await() }
    }

    /**
     * Hit the block at [at] with what the puppet holds until it breaks, at most [maxHits] times.
     *
     * @return how many hits it took
     */
    fun hitUntilBroken(at: Pos, maxHits: Int = 500): Int = scenario.action("$name hits $at until it breaks") {
        val target = scenario.at(at)
        val before = idAt(at)
        var hits = 0
        while (idAt(at) == before) {
            check(hits < maxHits) { "It still stands after $maxHits hits" }
            with(scenario) { puppet.hitBlock(target.x, target.y, target.z).await() }
            hits++
        }
        hits
    }

    // --- Inventory ---

    /**
     * Hold [quantity] of [itemId] in hand, or nothing if [itemId] is null.
     */
    fun hold(itemId: String?, quantity: Int = 1) =
        scenario.action("$name holds ${itemId?.let { "$quantity $it" } ?: "nothing"}") {
            with(scenario) { puppet.hold(itemId, quantity).await() }
        }

    /**
     * Be given [quantity] of [itemId], as picking them up does.
     */
    fun give(itemId: String, quantity: Int = 1) = scenario.action("$name is given $quantity $itemId") {
        with(scenario) { puppet.give(itemId, quantity).await() }
    }

    /**
     * How many of [itemId] the puppet carries.
     */
    fun count(itemId: String): Int = with(scenario) { puppet.count(itemId).await() }

    fun clearInventory() = scenario.action("$name empties its inventory") {
        with(scenario) { puppet.clearInventory().await() }
    }

    /**
     * Expect the puppet to carry [count] of [itemId].
     */
    fun expectCarrying(itemId: String, count: Int) {
        var found = 0
        scenario.eventually("$name carries $count $itemId", explain = { "It carries $found" }) {
            found = count(itemId)
            found == count
        }
    }

    // --- Moving ---

    /**
     * Walk to [to], step by step, as a player does.
     */
    fun walk(to: Pos) = scenario.action("$name walks to $to") {
        val target = scenario.at(to)
        with(scenario) { puppet.walkTo(target.x + HALF, target.y.toDouble(), target.z + HALF).await(WALK_TIMEOUT) }
    }

    /**
     * Move to [to] in [world], the scenario's own by default, at once.
     */
    fun teleport(to: Pos, world: World = scenario.world) =
        scenario.action("$name moves to $to${if (world === scenario.world) "" else " in ${world.name}"}") {
            val target = scenario.at(to)
            with(scenario) { puppet.teleport(target.x + HALF, target.y.toDouble(), target.z + HALF, world).await() }
        }

    /**
     * Leave the server and join again, with the same name and UUID, where the puppet stood. This actor goes on
     * standing for the puppet that joined.
     */
    fun rejoin() = scenario.action("$name leaves and joins again") {
        val old = puppet
        val position = with(scenario) { old.serverPosition().await() }
        val world = old.world() ?: scenario.world
        old.connection.close()
        val deadline = System.currentTimeMillis() + REJOIN_TIMEOUT.inWholeMilliseconds
        while (Universe.get().getPlayer(old.uuid) != null || scenario.puppets[old.name] != null) {
            check(System.currentTimeMillis() < deadline) { "${old.name} didn't leave" }
            Thread.sleep(POLL_MS)
        }
        val joined = with(scenario) { scenario.puppets.spawn(old.name, world, old.uuid).await() }
        puppet = joined
        with(scenario) { joined.teleport(position.x, position.y, position.z, world).await() }
    }

    /**
     * Hurt [target] by [amount]. Enough kills it.
     */
    fun attack(target: Actor, amount: Float) = scenario.action("$name hits ${target.name} for $amount") {
        with(scenario) { puppet.attack(target.puppet, amount).await() }
    }

    // --- Chat and commands ---

    fun say(text: String) = scenario.action("$name says \"$text\"") {
        puppet.say(text)
    }

    /**
     * Run [command], with or without the leading `/`.
     */
    fun command(command: String) = scenario.action("$name runs /${command.removePrefix("/")}") {
        puppet.command(command)
    }

    /**
     * Wait until the puppet is sent a chat message with translation [key], within [within].
     */
    fun expectChat(key: String, within: Duration = 2.seconds): PuppetEvent = scenario.expect("$name is told $key") {
        scenario.awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.CHAT && it.key == key }
            ?: scenario.fail("$name wasn't told $key. Last messages: ${chat.takeLast(LAST)}")
    }

    /**
     * Check that the puppet is not sent [key] during [during].
     */
    fun expectNoChat(key: String, during: Duration = 1.seconds) = scenario.expect("$name isn't told $key") {
        val event = scenario.awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.CHAT && it.key == key }
        if (event != null) scenario.fail("$name was told: ${event.text}")
    }

    /**
     * Wait until the puppet is sent a chat message whose text contains [text], within [within].
     */
    fun expectChatText(text: String, within: Duration = 2.seconds): PuppetEvent =
        scenario.expect("$name is told \"$text\"") {
            scenario.awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.CHAT && text in it.text }
                ?: scenario.fail("$name wasn't told \"$text\". Last messages: ${chat.takeLast(LAST)}")
        }

    /**
     * Check that the puppet is not sent a chat message containing [text] during [during].
     */
    fun expectNoChatText(text: String, during: Duration = 1.seconds) =
        scenario.expect("$name isn't told \"$text\"") {
            val event = scenario.awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.CHAT && text in it.text }
            if (event != null) scenario.fail("$name was told: ${event.text}")
        }

    // --- Notifications and titles ---

    /**
     * Wait until the puppet is sent a notification with translation [key], within [within].
     */
    fun expectNotification(key: String, within: Duration = 2.seconds): PuppetEvent =
        scenario.expect("$name is notified $key") {
            awaitNotification(within) { it.key == key }
                ?: scenario.fail("$name wasn't notified $key. Last notifications: ${notifications.takeLast(LAST)}")
        }

    /**
     * Check that the puppet is not sent notification [key] during [during].
     */
    fun expectNoNotification(key: String, during: Duration = 1.seconds) =
        scenario.expect("$name isn't notified $key") {
            val event = awaitNotification(during) { it.key == key }
            if (event != null) scenario.fail("$name was notified: ${event.text}")
        }

    /**
     * Wait until the puppet is sent a notification with [text] in either of its lines, within [within].
     */
    fun expectNotificationText(text: String, within: Duration = 2.seconds): PuppetEvent =
        scenario.expect("$name is notified \"$text\"") {
            awaitNotification(within) { it.shows(text) }
                ?: scenario.fail("$name wasn't notified \"$text\". Last: ${notifications.takeLast(LAST)}")
        }

    /**
     * Wait until the puppet is shown a title with translation [key], within [within].
     */
    fun expectTitle(key: String, within: Duration = 2.seconds): PuppetEvent =
        scenario.expect("$name is shown title $key") {
            awaitTitle(within) { it.key == key } ?: scenario.fail("$name wasn't shown title $key. $lastEvents")
        }

    /**
     * Check that the puppet is not shown title [key] during [during].
     */
    fun expectNoTitle(key: String, during: Duration = 1.seconds) = scenario.expect("$name isn't shown title $key") {
        val event = awaitTitle(during) { it.key == key }
        if (event != null) scenario.fail("$name was shown: ${event.text}")
    }

    /**
     * Wait until the puppet is shown a title with [text] in either of its lines, within [within].
     */
    fun expectTitleText(text: String, within: Duration = 2.seconds): PuppetEvent =
        scenario.expect("$name is shown title \"$text\"") {
            awaitTitle(within) { it.shows(text) } ?: scenario.fail("$name wasn't shown title \"$text\". $lastEvents")
        }

    private fun awaitNotification(within: Duration, match: (PuppetEvent) -> Boolean) =
        scenario.awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.NOTIFICATION && match(it) }

    private fun awaitTitle(within: Duration, match: (PuppetEvent) -> Boolean) =
        scenario.awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.TITLE_SHOWN && match(it) }

    private fun PuppetEvent.shows(part: String) = part in text || secondary?.contains(part) == true

    private val lastEvents get() = "Last events: ${events.takeLast(LAST)}"

    // --- HUDs ---

    /**
     * The custom HUD with [key], shown or not.
     */
    fun hud(key: String): HudView = HudView(this, scenario, key)

    /**
     * Wait until the HUD with [key] is on the puppet's screen.
     */
    fun expectHud(key: String, within: Duration = 2.seconds): HudView {
        val hud = hud(key)
        scenario.eventually("$name has HUD $key", within, { "It has ${puppet.huds.keys}" }) { hud.isShown }
        return hud
    }

    /**
     * Wait until the HUD with [key] is off the puppet's screen.
     */
    fun expectNoHud(key: String, within: Duration = 2.seconds) =
        scenario.eventually("$name has no HUD $key", within, { "It is still shown" }) { !hud(key).isShown }

    // --- The map ---

    /**
     * Wait until the marker with [id] is on the puppet's map.
     */
    fun expectMarker(id: String, within: Duration = 2.seconds): PuppetMarker {
        var found: PuppetMarker? = null
        scenario.eventually("$name's map shows $id", within, { "It shows ${markers.keys}" }) {
            found = markers[id]
            found != null
        }
        return checkNotNull(found)
    }

    /**
     * Wait until the marker with [id] is off the puppet's map.
     */
    fun expectNoMarker(id: String, within: Duration = 2.seconds) =
        scenario.eventually("$name's map doesn't show $id", within, { "It does" }) { id !in markers }

    /**
     * Wait until the puppet is sent a new picture of the part of the map over [at], as it is when blocks there change.
     */
    fun expectMapUpdate(at: Pos, within: Duration = 10.seconds) {
        val target = scenario.at(at)
        val since = scenario.lastAction
        var drawn: Long? = null
        val explain = { if (drawn == null) "It has no picture there" else "Its picture is from before" }
        scenario.eventually("$name's map is redrawn over $at", within, explain) {
            drawn = puppet.map.pictureAt(target.x, target.z)
            (drawn ?: 0L) >= since
        }
    }

    // --- Pages ---

    /**
     * Click [selector] on the open page, filling in [value] if the click captures one.
     */
    fun click(selector: String, value: String? = null) = scenario.action("$name clicks $selector") {
        check(puppet.click(selector, value)) { "$name's page binds nothing to $selector. Bound: ${page.bindings.keys}" }
    }

    /**
     * Close the open page, as pressing Escape does.
     */
    fun closePage() = scenario.action("$name closes its page") {
        puppet.closePage()
    }

    /**
     * Wait until the puppet has a page open whose class name ends with [pageClass].
     */
    fun expectPage(pageClass: String, within: Duration = 2.seconds): PageView =
        scenario.expect("$name sees $pageClass") {
            val opened = { event: PuppetEvent ->
                event.kind == PuppetEvent.Kind.PAGE_OPENED && event.key?.endsWith(pageClass) == true
            }
            scenario.awaitEvent(puppet, within, opened)
                ?: scenario.fail("$name has no $pageClass open. Last events: ${events.takeLast(LAST)}")
            page
        }

    /**
     * Check that no page opens for the puppet during [during].
     */
    fun expectNoPage(during: Duration = 1.seconds) = scenario.expect("$name sees no page") {
        val opened = scenario.awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.PAGE_OPENED }
        if (opened != null) scenario.fail("$name has ${opened.key} open")
    }

    override fun toString() = name

    private fun placeAndCheck(itemId: String, at: Pos): Boolean {
        val target = scenario.at(at)
        with(scenario) { puppet.placeBlock(itemId, target.x, target.y, target.z).await() }
        return idAt(at) == itemId
    }

    private fun idAt(at: Pos): String? = scenario.blockAt(at)?.id

    private companion object {
        const val HALF = 0.5
        const val LAST = 5
        const val POLL_MS = 50L
        val WALK_TIMEOUT = 30.seconds
        val REJOIN_TIMEOUT = 10.seconds
    }
}
