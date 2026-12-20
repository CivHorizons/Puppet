package net.civhorizons.puppet.scenario

import com.hypixel.hytale.codec.ExtraInfo
import com.hypixel.hytale.math.vector.Rotation3f
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType
import com.hypixel.hytale.server.core.entity.ExplosionConfig
import com.hypixel.hytale.server.core.entity.ExplosionUtils
import com.hypixel.hytale.server.core.modules.entity.damage.Damage
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations
import com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection
import com.hypixel.hytale.server.core.util.FillerBlockUtil
import com.hypixel.hytale.server.core.universe.world.SetBlockSettings
import com.hypixel.hytale.server.core.asset.type.blocktype.config.RotationTuple
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.PuppetEvent
import net.civhorizons.puppet.player.PuppetPage
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.player.blockTypeAt
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonDouble
import org.bson.BsonInt32
import org.bson.BsonString
import org.joml.Vector3d
import org.joml.Vector3i
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A scripted test: puppets act in a throwaway world, and the scenario checks what the server did.
 */
class Scenario(val name: String, val body: (ScenarioContext) -> Unit)

/**
 * A scenario that uses Puppet's own steps.
 */
fun scenario(name: String, body: ScenarioContext.() -> Unit) = Scenario(name) { it.body() }

/**
 * A scenario that uses a plugin's own steps: [context] wraps Puppet's context in the plugin's, usually a class that
 * delegates to it, such as `class MyScenarioContext(base: ScenarioContext) : ScenarioContext by base`.
 */
fun <C : ScenarioContext> scenario(context: (ScenarioContext) -> C, name: String, body: C.() -> Unit) =
    Scenario(name) { context(it).body() }

/**
 * A step that ran: what it did, how long it took, and why it failed, if it did.
 */
data class StepResult(val description: String, val millis: Long, val failure: String? = null)

/**
 * What a scenario can do. Everything here blocks until done, so scenarios read top to bottom.
 *
 * Positions are relative to the scenario's own [origin], one block above the flat ground's surface, so scenarios
 * never meet.
 *
 * A plugin adds steps for its own features in its own context, a class that delegates to this one and builds them
 * from [at], [onWorld], [action], [expect] and [onCleanUp]. If Puppet later gains a step of the same name, the
 * plugin's class fails to compile instead of one quietly replacing the other.
 */
@Suppress("TooManyFunctions")
interface ScenarioContext {
    val world: World
    val origin: Vector3i

    /**
     * Do something, as a named step. Expectations after it look at what happened from here on. A failure ends the
     * scenario.
     */
    fun <T> action(description: String, block: () -> T): T

    /**
     * Check something, as a named step. A failure ends the scenario.
     */
    fun <T> expect(description: String, block: () -> T): T

    /**
     * Expect [condition] to hold within [within], checking it repeatedly. [explain] says what was found instead.
     */
    fun eventually(description: String, within: Duration = 2.seconds, explain: () -> String, condition: () -> Boolean)

    /**
     * Run [block] after the scenario, pass or fail, to undo something it set up. The last added runs first.
     */
    fun onCleanUp(block: () -> Unit)

    /**
     * [name] with this run's tag added, so names never collide with earlier runs.
     */
    fun uniqueName(name: String): String

    /**
     * Connect a puppet standing at [x], [y], [z]. Its name ends in the run's tag, and it gets a fresh UUID so
     * nothing carries over from earlier runs.
     */
    fun puppet(role: String, x: Int = 0, y: Int = 1, z: Int = 0): Puppet

    fun place(by: Puppet, itemId: String, x: Int, y: Int, z: Int)

    fun walk(puppet: Puppet, x: Int, y: Int, z: Int)

    fun use(puppet: Puppet, x: Int, y: Int, z: Int)

    fun breakBlock(puppet: Puppet, x: Int, y: Int, z: Int)

    /**
     * [puppet] hits the block at [x], [y], [z] once with what it holds.
     *
     * @return true if the hit broke the block
     */
    fun hit(puppet: Puppet, x: Int, y: Int, z: Int): Boolean

    /**
     * [puppet] holds [quantity] of [itemId] in its hand, or nothing if [itemId] is null.
     */
    fun hold(puppet: Puppet, itemId: String?, quantity: Int = 1)

    /**
     * Give [puppet] [quantity] of [itemId], as picking them up does.
     */
    fun give(puppet: Puppet, itemId: String, quantity: Int = 1)

    /**
     * How many of [itemId] [puppet] carries.
     */
    fun countItem(puppet: Puppet, itemId: String): Int

    fun clearInventory(puppet: Puppet)

    /**
     * [attacker] hurts [target] by [amount]. Enough kills it.
     */
    fun attack(attacker: Puppet, target: Puppet, amount: Float)

    /**
     * Move [puppet] to [x], [y], [z] in [world], the scenario's own by default.
     */
    fun teleport(puppet: Puppet, x: Int, y: Int, z: Int, world: World = this.world)

    /**
     * [puppet] leaves the server and joins again, with the same name and UUID, where it stood.
     *
     * @return the puppet that joined; the old one is gone
     */
    fun rejoin(puppet: Puppet): Puppet

    /**
     * A blast at [x], [y], [z] that damages blocks within [radius], with no entity behind it. It hurts no entities.
     * [power] is the damage, in full block breaks, at its centre; it falls off with distance.
     */
    fun explode(x: Int, y: Int, z: Int, radius: Int = 3, power: Float = 2f)

    /**
     * Another flat world for this scenario alone, removed when it ends.
     */
    fun createWorld(): World

    /**
     * [puppet] says [text] in chat.
     */
    fun say(puppet: Puppet, text: String)

    /**
     * Run [command] as [puppet], with or without the leading `/`.
     */
    fun command(puppet: Puppet, command: String)

    /**
     * [puppet] clicks [selector] on its open page.
     */
    fun click(puppet: Puppet, selector: String, value: String? = null)

    /**
     * Wait until [puppet] is sent a chat message with translation [key], within [within].
     */
    fun expectChat(puppet: Puppet, key: String, within: Duration = 2.seconds): PuppetEvent

    /**
     * Check that [puppet] is not sent [key] during [during].
     */
    fun expectNoChat(puppet: Puppet, key: String, during: Duration = 1.seconds)

    /**
     * Wait until [puppet] is sent a chat message whose text contains [text], within [within].
     */
    fun expectChatText(puppet: Puppet, text: String, within: Duration = 2.seconds): PuppetEvent

    /**
     * Check that [puppet] is not sent a chat message containing [text] during [during].
     */
    fun expectNoChatText(puppet: Puppet, text: String, during: Duration = 1.seconds)

    /**
     * Close [puppet]'s open page, as pressing Escape does.
     */
    fun closePage(puppet: Puppet)

    /**
     * Wait until [puppet] has a page open whose class name ends with [pageClass].
     */
    fun expectPage(puppet: Puppet, pageClass: String, within: Duration = 2.seconds): PuppetPage

    /**
     * Check that no page opens for [puppet] during [during].
     */
    fun expectNoPage(puppet: Puppet, during: Duration = 1.seconds)

    fun pause(duration: Duration)

    fun fail(message: String): Nothing

    /**
     * The block at [x], [y], [z], read on the world thread.
     */
    fun blockAt(x: Int, y: Int, z: Int): BlockType?

    /**
     * The world position of [x], [y], [z].
     */
    fun at(x: Int, y: Int, z: Int): Vector3i

    /**
     * Run [block] on the scenario world's thread and wait for it.
     */
    fun <T> onWorld(block: () -> T): T

    fun <T> CompletableFuture<T>.await(timeout: Duration = 10.seconds): T
}

/**
 * Puppet's own steps, which every plugin's context delegates to.
 */
@Suppress("TooManyFunctions")
internal class PuppetScenarioContext(
    override val world: World,
    private val puppets: Puppets,
    override val origin: Vector3i,
    private val tag: String,
) : ScenarioContext {
    // Read by the Scenarios page while the scenario runs
    val steps: MutableList<StepResult> = CopyOnWriteArrayList()

    /**
     * The step running now, if any.
     */
    @Volatile
    var currentStep: String? = null
        private set
    internal val spawned = mutableListOf<Puppet>()
    private val cleanUps = mutableListOf<() -> Unit>()

    // Expectations look at what arrived since the last action began
    @Volatile
    private var lastAction = 0L

    override fun <T> action(description: String, block: () -> T): T {
        lastAction = System.currentTimeMillis()
        return record(description, block)
    }

    override fun <T> expect(description: String, block: () -> T): T = record("Expect $description", block)

    override fun eventually(description: String, within: Duration, explain: () -> String, condition: () -> Boolean) =
        expect(description) {
            val deadline = System.currentTimeMillis() + within.inWholeMilliseconds
            while (!condition()) {
                if (System.currentTimeMillis() >= deadline) fail(explain())
                Thread.sleep(POLL_MS)
            }
        }

    override fun onCleanUp(block: () -> Unit) {
        cleanUps += block
    }

    override fun uniqueName(name: String) = "${name}_$tag"

    override fun puppet(role: String, x: Int, y: Int, z: Int): Puppet = action("$role joins at $x, $y, $z") {
        val puppet = puppets.spawn(uniqueName(role.take(ROLE_LENGTH)), world, UUID.randomUUID()).await()
        spawned += puppet
        val at = at(x, y, z)
        puppet.teleport(at.x + HALF, at.y.toDouble(), at.z + HALF, world).await()
        puppet
    }

    override fun place(by: Puppet, itemId: String, x: Int, y: Int, z: Int) =
        action("${by.name} places $itemId at $x, $y, $z") {
            val at = at(x, y, z)
            by.placeBlock(itemId, at.x, at.y, at.z).await()
            val placed = blockAt(x, y, z)?.id
            check(placed == itemId) { "Expected $itemId at $x, $y, $z but found $placed" }
        }

    override fun walk(puppet: Puppet, x: Int, y: Int, z: Int) = action("${puppet.name} walks to $x, $y, $z") {
        val at = at(x, y, z)
        puppet.walkTo(at.x + HALF, at.y.toDouble(), at.z + HALF).await(WALK_TIMEOUT)
    }

    override fun use(puppet: Puppet, x: Int, y: Int, z: Int) = action("${puppet.name} uses $x, $y, $z") {
        val at = at(x, y, z)
        puppet.useBlock(at.x, at.y, at.z).await()
        Unit
    }

    override fun breakBlock(puppet: Puppet, x: Int, y: Int, z: Int) = action("${puppet.name} breaks $x, $y, $z") {
        val at = at(x, y, z)
        puppet.breakBlock(at.x, at.y, at.z).await()
    }

    override fun hit(puppet: Puppet, x: Int, y: Int, z: Int): Boolean = action("${puppet.name} hits $x, $y, $z") {
        val at = at(x, y, z)
        puppet.hitBlock(at.x, at.y, at.z).await()
    }

    override fun hold(puppet: Puppet, itemId: String?, quantity: Int) =
        action("${puppet.name} holds ${itemId?.let { "$quantity $it" } ?: "nothing"}") {
            puppet.hold(itemId, quantity).await()
        }

    override fun give(puppet: Puppet, itemId: String, quantity: Int) =
        action("${puppet.name} is given $quantity $itemId") {
            puppet.give(itemId, quantity).await()
        }

    override fun countItem(puppet: Puppet, itemId: String): Int = puppet.count(itemId).await()

    override fun clearInventory(puppet: Puppet) = action("${puppet.name} empties its inventory") {
        puppet.clearInventory().await()
    }

    override fun attack(attacker: Puppet, target: Puppet, amount: Float) =
        action("${attacker.name} hits ${target.name} for $amount") {
            attacker.attack(target, amount).await()
        }

    override fun teleport(puppet: Puppet, x: Int, y: Int, z: Int, world: World) =
        action("${puppet.name} moves to $x, $y, $z${if (world === this.world) "" else " in ${world.name}"}") {
            val at = at(x, y, z)
            puppet.teleport(at.x + HALF, at.y.toDouble(), at.z + HALF, world).await()
        }

    override fun rejoin(puppet: Puppet): Puppet = action("${puppet.name} leaves and joins again") {
        val position = puppet.serverPosition().await()
        val world = puppet.world() ?: this.world
        puppet.connection.close()
        val deadline = System.currentTimeMillis() + REJOIN_TIMEOUT.inWholeMilliseconds
        while (Universe.get().getPlayer(puppet.uuid) != null || puppets[puppet.name] != null) {
            check(System.currentTimeMillis() < deadline) { "${puppet.name} didn't leave" }
            Thread.sleep(POLL_MS)
        }
        val joined = puppets.spawn(puppet.name, world, puppet.uuid).await()
        spawned.remove(puppet)
        spawned += joined
        joined.teleport(position.x, position.y, position.z, world).await()
        joined
    }

    override fun explode(x: Int, y: Int, z: Int, radius: Int, power: Float) = action("An explosion at $x, $y, $z") {
        // The tool decides what the blast can break, as for a real explosion
        val specs = BsonArray(EXPLOSION_GATHER_TYPES.map {
            BsonDocument("GatherType", BsonString(it)).append("Power", BsonDouble(power.toDouble()))
        })
        val config = BsonDocument()
            .append("DamageEntities", BsonBoolean.FALSE)
            .append("BlockDamageRadius", BsonInt32(radius))
            .append("BlockDropChance", BsonDouble(0.0))
            .append("ItemTool", BsonDocument("Specs", specs))
            .let { checkNotNull(ExplosionConfig.CODEC.decode(it, ExtraInfo.THREAD_LOCAL.get())) }
        val at = at(x, y, z)
        onWorld {
            ExplosionUtils.performExplosion(
                Damage.NULL_SOURCE, Vector3d(at.x + HALF, at.y + HALF, at.z + HALF), Rotation3f(), config, null,
                world.entityStore.store, world.chunkStore.store,
            )
        }
    }

    override fun createWorld(): World = action("A second world is made") {
        val name = "puppet-${uniqueName("extra").lowercase()}"
        val created = addScenarioWorld(name)
        onCleanUp {
            val path = created.savePath
            Universe.get().removeWorld(name)
            if (java.nio.file.Files.exists(path)) {
                java.nio.file.Files.walk(path).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::delete)
                }
            }
        }
        created
    }

    override fun say(puppet: Puppet, text: String) = action("${puppet.name} says \"$text\"") {
        puppet.say(text)
    }

    override fun command(puppet: Puppet, command: String) =
        action("${puppet.name} runs /${command.removePrefix("/")}") {
            puppet.command(command)
        }

    override fun click(puppet: Puppet, selector: String, value: String?) = action("${puppet.name} clicks $selector") {
        check(puppet.click(selector, value)) { "${puppet.name}'s page binds nothing to $selector" }
    }

    override fun expectChat(puppet: Puppet, key: String, within: Duration): PuppetEvent =
        expect("${puppet.name} is told $key") {
            awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.CHAT && it.key == key }
                ?: fail("${puppet.name} wasn't told $key. Last messages: ${puppet.chat.takeLast(LAST)}")
        }

    override fun expectNoChat(puppet: Puppet, key: String, during: Duration) =
        expect("${puppet.name} isn't told $key") {
            val event = awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.CHAT && it.key == key }
            if (event != null) fail("${puppet.name} was told: ${event.text}")
        }

    override fun expectChatText(puppet: Puppet, text: String, within: Duration): PuppetEvent =
        expect("${puppet.name} is told \"$text\"") {
            awaitEvent(puppet, within) { it.kind == PuppetEvent.Kind.CHAT && text in it.text }
                ?: fail("${puppet.name} wasn't told \"$text\". Last messages: ${puppet.chat.takeLast(LAST)}")
        }

    override fun expectNoChatText(puppet: Puppet, text: String, during: Duration) =
        expect("${puppet.name} isn't told \"$text\"") {
            val event = awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.CHAT && text in it.text }
            if (event != null) fail("${puppet.name} was told: ${event.text}")
        }

    override fun closePage(puppet: Puppet) = action("${puppet.name} closes its page") {
        puppet.closePage()
    }

    override fun expectPage(puppet: Puppet, pageClass: String, within: Duration): PuppetPage =
        expect("${puppet.name} sees $pageClass") {
            val opened = { event: PuppetEvent ->
                event.kind == PuppetEvent.Kind.PAGE_OPENED && event.key?.endsWith(pageClass) == true
            }
            awaitEvent(puppet, within, opened)
                ?: fail("${puppet.name} has no $pageClass open. Last events: ${puppet.events.takeLast(LAST)}")
            puppet.page!!
        }

    override fun expectNoPage(puppet: Puppet, during: Duration) = expect("${puppet.name} sees no page") {
        val opened = awaitEvent(puppet, during) { it.kind == PuppetEvent.Kind.PAGE_OPENED }
        if (opened != null) fail("${puppet.name} has ${opened.key} open")
    }

    override fun pause(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

    override fun fail(message: String): Nothing = throw AssertionError(message)

    override fun blockAt(x: Int, y: Int, z: Int): BlockType? = onWorld { blockTypeAt(world.chunkStore, at(x, y, z)) }

    override fun at(x: Int, y: Int, z: Int) = Vector3i(origin.x + x, origin.y + y, origin.z + z)

    override fun <T> onWorld(block: () -> T): T {
        val future = CompletableFuture<T>()
        world.execute { runCatching(block).fold(future::complete, future::completeExceptionally) }
        return future.await()
    }

    override fun <T> CompletableFuture<T>.await(timeout: Duration): T =
        get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    internal fun cleanUp() {
        cleanUps.asReversed().forEach { runCatching(it) }
        runCatching { clearArea() }
        runCatching { restoreGround() }
        spawned.forEach { puppets.remove(it.name) }
    }

    // The area's ground as it was before the scenario: block ids, column by column, top down
    private var ground: IntArray? = null

    /**
     * Remember the area's ground, so clean-up can mend whatever the scenario dug or blew out of it.
     */
    internal fun snapshotGround() {
        loadGround()
        ground = onWorld {
            val grid = world.chunkStore
            val ids = IntArray(AREA_WIDTH * AREA_WIDTH * GROUND_DEPTH)
            forEachGroundBlock { i, x, y, z -> ids[i] = blockIdAt(grid, x, y, z) ?: UNKNOWN }
            ids
        }
    }

    private fun restoreGround() {
        val ids = ground ?: return
        loadGround()
        val mended = onWorld {
            val grid = world.chunkStore
            var count = 0
            forEachGroundBlock { i, x, y, z ->
                val id = ids[i]
                val now = blockIdAt(grid, x, y, z)
                if (id != UNKNOWN && now != null && now != id) {
                    setBlockId(grid, x, y, z, id)
                    count++
                }
            }
            count
        }
        if (mended > 0) PuppetPlugin.LOGGER.atInfo().log("Mended %d ground blocks at %s", mended, origin)
    }

    // Load the chunk sections under the area, which a scenario that hasn't started yet may not have loaded
    private fun loadGround() {
        val offsets = (-AREA_RADIUS..AREA_RADIUS step SECTION_STEP) + AREA_RADIUS
        val heights = setOf(maxOf(0, origin.y + 1 - GROUND_DEPTH), origin.y)
        val sections = onWorld {
            val grid = world.chunkStore
            buildList {
                for (dx in offsets) for (dz in offsets) for (y in heights) {
                    add(grid.getChunkSectionReferenceAtBlockAsync(origin.x + dx, y, origin.z + dz))
                }
            }
        }
        sections.forEach { runCatching { it.await() } }
    }

    private inline fun forEachGroundBlock(action: (Int, Int, Int, Int) -> Unit) {
        var i = 0
        val depth = 0 downTo 1 - GROUND_DEPTH
        for (dx in -AREA_RADIUS..AREA_RADIUS) for (dz in -AREA_RADIUS..AREA_RADIUS) for (dy in depth) {
            val y = origin.y + dy
            if (y >= 0) action(i, origin.x + dx, y, origin.z + dz)
            i++
        }
    }

    private fun blockIdAt(grid: ChunkGrid, x: Int, y: Int, z: Int): Int? {
        val section = grid.getChunkSectionReferenceAtBlock(x, y, z)?.takeIf { it.isValid } ?: return null
        return grid.store.getComponent(section, BlockSection.getComponentType())?.get(x, y, z)
    }

    private fun setBlockId(grid: ChunkGrid, x: Int, y: Int, z: Int, id: Int) {
        val section = grid.getChunkSectionReferenceAtBlock(x, y, z)?.takeIf { it.isValid } ?: return
        val type = if (id == BlockType.EMPTY_ID) BlockType.EMPTY else BlockType.getAssetMap().getAsset(id) ?: return
        BlockOperations.setBlock(
            grid, section, x, y, z, id, type, RotationTuple.NONE_INDEX, FillerBlockUtil.NO_FILLER,
            SetBlockSettings.NONE,
        )
    }

    // Areas are reused by later scenarios, so nothing built here may be left in their way. Blocks are removed
    // directly, without break events, so plugins see nothing break.
    private fun clearArea() = onWorld {
        val grid = world.chunkStore
        for (dx in -AREA_RADIUS..AREA_RADIUS) for (dz in -AREA_RADIUS..AREA_RADIUS) for (dy in 1..AREA_HEIGHT) {
            val x = origin.x + dx
            val y = origin.y + dy
            val z = origin.z + dz
            val section = grid.getChunkSectionReferenceAtBlock(x, y, z)?.takeIf { it.isValid }
            val blocks = section?.let { grid.store.getComponent(it, BlockSection.getComponentType()) }
            if (section != null && blocks != null && blocks.get(x, y, z) != BlockType.EMPTY_ID) {
                BlockOperations.setBlock(
                    grid, section, x, y, z, BlockType.EMPTY_ID, BlockType.EMPTY, RotationTuple.NONE_INDEX,
                    FillerBlockUtil.NO_FILLER, SetBlockSettings.NONE,
                )
            }
        }
    }

    // Any failure, assertion or crash, fails the step and is reported
    @Suppress("TooGenericExceptionCaught")
    private fun <T> record(description: String, block: () -> T): T {
        val start = System.currentTimeMillis()
        val outer = currentStep
        currentStep = description
        return try {
            block().also { steps += StepResult(description, System.currentTimeMillis() - start) }
        } catch (e: Throwable) {
            val cause = (e as? ExecutionException)?.cause ?: e
            steps += StepResult(description, System.currentTimeMillis() - start, cause.message ?: cause.toString())
            throw ScenarioFailed(description, cause)
        } finally {
            currentStep = outer
        }
    }

    private fun awaitEvent(puppet: Puppet, within: Duration, match: (PuppetEvent) -> Boolean): PuppetEvent? {
        val since = lastAction
        val deadline = System.currentTimeMillis() + within.inWholeMilliseconds
        while (true) {
            puppet.events.firstOrNull { it.at >= since && match(it) }?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(POLL_MS)
        }
    }

    private companion object {
        const val ROLE_LENGTH = 8
        const val HALF = 0.5
        const val LAST = 5
        const val POLL_MS = 50L
        val EXPLOSION_GATHER_TYPES = listOf("SoftBlocks", "Soils", "Woods", "Rocks", "Benches")
        // Half an area's width, and how high scenarios build
        const val AREA_RADIUS = 24
        const val AREA_HEIGHT = 10
        const val AREA_WIDTH = AREA_RADIUS * 2 + 1

        // How far down clean-up mends the ground
        const val GROUND_DEPTH = 8
        const val UNKNOWN = -1

        // Narrower than a chunk section, so loading every this many blocks reaches every section
        const val SECTION_STEP = 16
        val WALK_TIMEOUT = 30.seconds
        val REJOIN_TIMEOUT = 10.seconds
    }
}

class ScenarioFailed(val step: String, cause: Throwable) : RuntimeException("$step: ${cause.message}", cause)

/**
 * A plugin's scenarios. The runner finds every implementation named in a file called
 * `META-INF/services/net.civhorizons.puppet.scenario.ScenarioSuite` on the classpath.
 */
interface ScenarioSuite {
    val scenarios: List<Scenario>
}
