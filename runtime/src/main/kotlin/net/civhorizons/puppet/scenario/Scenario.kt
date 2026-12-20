package net.civhorizons.puppet.scenario

import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType
import com.hypixel.hytale.server.core.universe.world.World
import net.civhorizons.puppet.player.Puppet
import net.civhorizons.puppet.player.PuppetEvent
import net.civhorizons.puppet.player.PuppetPage
import net.civhorizons.puppet.player.Puppets
import net.civhorizons.puppet.player.blockTypeAt
import org.joml.Vector3i
import java.util.UUID
import java.util.concurrent.CompletableFuture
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
    val steps = mutableListOf<StepResult>()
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
        spawned.forEach { puppets.remove(it.name) }
    }

    // Any failure, assertion or crash, fails the step and is reported
    @Suppress("TooGenericExceptionCaught")
    private fun <T> record(description: String, block: () -> T): T {
        val start = System.currentTimeMillis()
        return try {
            block().also { steps += StepResult(description, System.currentTimeMillis() - start) }
        } catch (e: Throwable) {
            val cause = (e as? ExecutionException)?.cause ?: e
            steps += StepResult(description, System.currentTimeMillis() - start, cause.message ?: cause.toString())
            throw ScenarioFailed(description, cause)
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
        val WALK_TIMEOUT = 30.seconds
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
