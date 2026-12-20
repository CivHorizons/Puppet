package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType
import com.hypixel.hytale.server.core.universe.world.World
import org.joml.Vector3i
import java.time.Instant
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a scenario can do besides what its puppets do, which are steps on each [Actor]. Everything here blocks until
 * done, so scenarios read top to bottom.
 *
 * Positions are [Pos]es relative to the scenario's own [origin], one block above the flat ground's surface, so
 * scenarios never meet.
 *
 * A plugin adds steps for its own features in its own context, a class that delegates to this one, as interfaces
 * extending this one. Steps a puppet takes are extensions on [Actor] declared there, such as
 * `fun Actor.placeReinforced(...)`; the rest are plain functions. They are built from [action], [expect],
 * [eventually], [at], [onWorld] and [onCleanUp]. If Puppet later gains a step of the same name, the scenarios fail to
 * compile (the Puppet Gradle plugin makes a shadowed extension an error) instead of one quietly replacing the other.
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

    // --- Puppets ---

    /**
     * Connect a puppet standing at [at]. Its name ends in the run's tag, and it gets a fresh UUID so nothing carries
     * over from earlier runs.
     */
    fun puppet(role: String, at: Pos = pos(0, 1, 0)): Actor

    /**
     * Connect a puppet standing a couple of blocks from where [near] joined, at a spot no other puppet joined at.
     */
    fun puppet(role: String, near: Actor): Actor

    // --- Blocks ---

    /**
     * The block at [at], read on the world thread.
     */
    fun blockAt(at: Pos): BlockType?

    /**
     * Expect the block at [at] to be [blockId], or empty if null.
     */
    fun expectBlock(at: Pos, blockId: String?)

    /**
     * A blast at [at] that damages blocks within [radius], with no entity behind it. It hurts no entities.
     * [power] is the damage, in full block breaks, at its centre; it falls off with distance.
     */
    fun explode(at: Pos, radius: Int = 3, power: Float = 2f)

    // --- Worlds and time ---

    /**
     * Another flat world for this scenario alone, removed when it ends.
     */
    fun createWorld(): World

    /**
     * Stop the world: entities, blocks and game time stand still, while world tasks such as [onWorld] still run.
     * Puppets can't walk while it is paused. The world resumes when the scenario ends. Needs `ownWorld = true`.
     */
    fun pauseWorld()

    fun resumeWorld()

    /**
     * Let the world run for at least [ticks] ticks, then pause it again if it was paused. Needs `ownWorld = true`.
     */
    fun advanceTicks(ticks: Int)

    /**
     * The world's game time.
     */
    fun gameTime(): Instant

    /**
     * Move the world's game time forward by [duration], at once. Needs `ownWorld = true`.
     */
    fun advanceGameTime(duration: Duration)

    // --- Plumbing ---

    /**
     * The world position of [pos].
     */
    fun at(pos: Pos): Vector3i

    /**
     * Run [block] on the scenario world's thread and wait for it.
     */
    fun <T> onWorld(block: () -> T): T

    fun <T> CompletableFuture<T>.await(timeout: Duration = 10.seconds): T

    fun pause(duration: Duration)

    fun fail(message: String): Nothing
}
