package net.civhorizons.puppet.scenario

import com.hypixel.hytale.codec.ExtraInfo
import com.hypixel.hytale.math.vector.Rotation3f
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType
import com.hypixel.hytale.server.core.asset.type.blocktype.config.RotationTuple
import com.hypixel.hytale.server.core.entity.ExplosionConfig
import com.hypixel.hytale.server.core.entity.ExplosionUtils
import com.hypixel.hytale.server.core.modules.entity.damage.Damage
import com.hypixel.hytale.server.core.modules.time.WorldTimeResource
import com.hypixel.hytale.server.core.universe.Universe
import com.hypixel.hytale.server.core.universe.world.SetBlockSettings
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection
import com.hypixel.hytale.server.core.universe.world.storage.ChunkGrid
import com.hypixel.hytale.server.core.util.FillerBlockUtil
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.PuppetEvent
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
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Puppet's own steps, which every plugin's context delegates to.
 *
 * @param suiteClass the class of the suite the scenario is in, to find the scenario's line when a step fails
 * @param ownsWorld whether [world] is this scenario's alone
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal class PuppetScenarioContext(
    override val world: World,
    internal val puppets: Puppets,
    override val origin: Vector3i,
    private val tag: String,
    private val suiteClass: String? = null,
    private val ownsWorld: Boolean = false,
) : ScenarioContext {
    // Read by the Scenarios page while the scenario runs
    val steps: MutableList<StepResult> = CopyOnWriteArrayList()

    /**
     * The step running now, if any.
     */
    @Volatile
    var currentStep: String? = null
        private set
    internal val actors = CopyOnWriteArrayList<Actor>()
    private val cleanUps = mutableListOf<() -> Unit>()

    // Expectations look at what arrived since the last action began
    @Volatile
    internal var lastAction = 0L
        private set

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

    // --- Puppets ---

    override fun puppet(role: String, at: Pos): Actor = action("$role joins at $at") { spawn(role, at) }

    override fun puppet(role: String, near: Actor): Actor {
        val taken = actors.map { it.joinedAt }.toSet()
        val spot = NEAR_OFFSETS.map { near.joinedAt + it }.firstOrNull { it !in taken }
            ?: fail("There is no free spot near ${near.name}")
        return action("$role joins near ${near.name}, at $spot") { spawn(role, spot) }
    }

    private fun spawn(role: String, at: Pos): Actor {
        val puppet = puppets.spawn(uniqueName(role.take(ROLE_LENGTH)), world, UUID.randomUUID()).await()
        val actor = Actor(this, puppet, at)
        actors += actor
        val target = at(at)
        puppet.teleport(target.x + HALF, target.y.toDouble(), target.z + HALF, world).await()
        return actor
    }

    // --- Blocks ---

    override fun blockAt(at: Pos): BlockType? = onWorld { blockTypeAt(world.chunkStore, at(at)) }

    override fun expectBlock(at: Pos, blockId: String?) {
        var found: String? = null
        eventually("$at is ${blockId ?: "empty"}", explain = { "It is ${found ?: "empty"}" }) {
            found = blockAt(at)?.id?.takeUnless { it == EMPTY }
            found == blockId
        }
    }

    override fun explode(at: Pos, radius: Int, power: Float) = action("An explosion at $at") {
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
        val target = at(at)
        onWorld {
            ExplosionUtils.performExplosion(
                Damage.NULL_SOURCE, Vector3d(target.x + HALF, target.y + HALF, target.z + HALF), Rotation3f(), config,
                null, world.entityStore.store, world.chunkStore.store,
            )
        }
    }

    // --- Worlds and time ---

    override fun createWorld(): World = action("A second world is made") {
        val name = "puppet-${uniqueName("extra").lowercase()}"
        val created = addScenarioWorld(name)
        onCleanUp { removeScenarioWorld(name, created) }
        created
    }

    override fun pauseWorld() = action("The world pauses") {
        requireOwnWorld("pauseWorld")
        onWorld { world.setPaused(true) }
        onCleanUp { onWorld { world.setPaused(false) } }
    }

    override fun resumeWorld() = action("The world resumes") {
        requireOwnWorld("resumeWorld")
        onWorld { world.setPaused(false) }
    }

    override fun advanceTicks(ticks: Int) = action("The world runs $ticks ticks") {
        requireOwnWorld("advanceTicks")
        val wasPaused = world.isPaused
        val target = world.tick + ticks
        if (wasPaused) onWorld { world.setPaused(false) }
        try {
            val deadline = System.currentTimeMillis() + TICK_TIMEOUT.inWholeMilliseconds
            while (world.tick < target) {
                check(System.currentTimeMillis() < deadline) { "The world reached tick ${world.tick}, not $target" }
                Thread.sleep(TICK_POLL_MS)
            }
        } finally {
            if (wasPaused) onWorld { world.setPaused(true) }
        }
    }

    override fun gameTime(): Instant = onWorld { worldTime().gameTime }

    override fun advanceGameTime(duration: Duration) = action("The world's clock moves on $duration") {
        requireOwnWorld("advanceGameTime")
        onWorld {
            val time = worldTime()
            time.setGameTime(time.gameTime.plus(duration.toJavaDuration()), world, world.entityStore.store)
        }
    }

    private fun worldTime(): WorldTimeResource =
        world.entityStore.store.getResource(WorldTimeResource.getResourceType())

    private fun requireOwnWorld(step: String) {
        check(ownsWorld) {
            "$step changes the whole world, which other scenarios share. Give this scenario its own: " +
                "@Scenario(ownWorld = true)"
        }
    }

    // --- Plumbing ---

    override fun at(pos: Pos) = Vector3i(origin.x + pos.x, origin.y + pos.y, origin.z + pos.z)

    override fun <T> onWorld(block: () -> T): T {
        val future = CompletableFuture<T>()
        world.execute { runCatching(block).fold(future::complete, future::completeExceptionally) }
        return future.await()
    }

    override fun <T> CompletableFuture<T>.await(timeout: Duration): T =
        get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    override fun pause(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

    override fun fail(message: String): Nothing = throw AssertionError(message)

    internal fun awaitEvent(puppet: Puppet, within: Duration, match: (PuppetEvent) -> Boolean): PuppetEvent? {
        val since = lastAction
        val deadline = System.currentTimeMillis() + within.inWholeMilliseconds
        while (true) {
            puppet.events.firstOrNull { it.at >= since && match(it) }?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(POLL_MS)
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
            val line = suiteClass?.let(::currentLineIn)
            val message = cause.message ?: cause.toString()
            steps += StepResult(description, System.currentTimeMillis() - start, message, line)
            throw ScenarioFailed(description, cause)
        } finally {
            currentStep = outer
        }
    }

    // --- After the scenario ---

    internal fun cleanUp() {
        cleanUps.asReversed().forEach { runCatching(it) }
        runCatching { clearArea() }
        runCatching { restoreGround() }
        actors.forEach { puppets.remove(it.puppet.name) }
    }

    /**
     * What the scenario left behind, for someone working out why it failed: each puppet's position, page and last
     * events, and the blocks standing in its area.
     */
    internal fun snapshot(): String = buildString {
        appendLine("Puppets, at positions relative to the scenario's origin:")
        actors.forEach { actor -> describe(actor) }
        appendLine("Blocks standing in the area:")
        val blocks = runCatching { standingBlocks() }.getOrElse { listOf("(couldn't read them: ${it.message})") }
        if (blocks.isEmpty()) appendLine("  none")
        blocks.take(SNAPSHOT_BLOCKS).forEach { appendLine("  $it") }
        if (blocks.size > SNAPSHOT_BLOCKS) appendLine("  ...and ${blocks.size - SNAPSHOT_BLOCKS} more")
    }

    private fun StringBuilder.describe(actor: Actor) {
        val puppet = actor.puppet
        val position = runCatching { puppet.serverPosition().await(SNAPSHOT_TIMEOUT) }.getOrNull()
        val where = position?.let {
            "%.1f, %.1f, %.1f".format(it.x - origin.x, it.y - origin.y, it.z - origin.z)
        } ?: "unknown"
        val elsewhere = puppet.world()?.takeIf { it !== world }?.let { " in ${it.name}" }.orEmpty()
        appendLine("  ${puppet.name} at $where$elsewhere")
        val page = puppet.page
        if (page == null) {
            appendLine("    no page open")
        } else {
            appendLine("    page ${page.key}")
            page.snapshot().entries.take(SNAPSHOT_LINES).forEach { (selector, value) ->
                appendLine("      $selector = $value")
            }
            if (page.bindings.isNotEmpty()) {
                appendLine("      clickable: ${page.bindings.keys.take(SNAPSHOT_LINES).joinToString()}")
            }
        }
        puppet.huds.values.forEach { hud ->
            appendLine("    HUD ${hud.key}")
            hud.snapshot().entries.take(SNAPSHOT_LINES).forEach { (selector, value) ->
                appendLine("      $selector = $value")
            }
        }
        val events = puppet.events.takeLast(SNAPSHOT_LINES)
        appendLine(if (events.isEmpty()) "    sent nothing" else "    last sent:")
        events.forEach { appendLine("      $it") }
    }

    private fun standingBlocks(): List<String> = onWorld {
        val grid = world.chunkStore
        buildList {
            forEachAreaBlock { x, y, z ->
                val id = blockIdAt(grid, x, y, z)
                if (id != null && id != BlockType.EMPTY_ID) {
                    val name = BlockType.getAssetMap().getAsset(id)?.id ?: "#$id"
                    add("$name at ${x - origin.x}, ${y - origin.y}, ${z - origin.z}")
                }
            }
        }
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

    private inline fun forEachAreaBlock(action: (Int, Int, Int) -> Unit) {
        for (dx in -AREA_RADIUS..AREA_RADIUS) for (dz in -AREA_RADIUS..AREA_RADIUS) for (dy in 1..AREA_HEIGHT) {
            action(origin.x + dx, origin.y + dy, origin.z + dz)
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
        forEachAreaBlock { x, y, z ->
            val id = blockIdAt(grid, x, y, z)
            if (id != null && id != BlockType.EMPTY_ID) setBlockId(grid, x, y, z, BlockType.EMPTY_ID)
        }
    }

    private companion object {
        const val ROLE_LENGTH = 8
        const val HALF = 0.5
        const val POLL_MS = 50L
        const val TICK_POLL_MS = 5L
        const val EMPTY = "Empty"
        val EXPLOSION_GATHER_TYPES = listOf("SoftBlocks", "Soils", "Woods", "Rocks", "Benches")

        // Where puppet(near = ...) puts a puppet, relative to where the other joined: two blocks away, then further
        val NEAR_OFFSETS = listOf(
            pos(2, 0, 0), pos(-2, 0, 0), pos(0, 0, 2), pos(0, 0, -2),
            pos(2, 0, 2), pos(-2, 0, 2), pos(2, 0, -2), pos(-2, 0, -2),
            pos(4, 0, 0), pos(-4, 0, 0), pos(0, 0, 4), pos(0, 0, -4),
        )

        // Half an area's width, and how high scenarios build
        const val AREA_RADIUS = 24
        const val AREA_HEIGHT = 10
        const val AREA_WIDTH = AREA_RADIUS * 2 + 1

        // How far down clean-up mends the ground
        const val GROUND_DEPTH = 8
        const val UNKNOWN = -1

        // Narrower than a chunk section, so loading every this many blocks reaches every section
        const val SECTION_STEP = 16

        val TICK_TIMEOUT = 30.seconds

        const val SNAPSHOT_LINES = 15
        const val SNAPSHOT_BLOCKS = 60
        val SNAPSHOT_TIMEOUT = 2.seconds
    }
}

/**
 * Remove the scenario world [name] and its files.
 */
internal fun removeScenarioWorld(name: String, world: World) {
    val path = world.savePath
    runCatching { Universe.get().removeWorld(name) }
    if (Files.exists(path)) {
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
