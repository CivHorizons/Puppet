package net.civhorizons.puppet.command

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.command.system.CommandContext
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.World
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import net.civhorizons.puppet.scenario.ScenarioReports
import com.hypixel.hytale.server.core.entity.entities.Player
import net.civhorizons.puppet.scenario.RunListener
import net.civhorizons.puppet.scenario.ScenarioResult
import net.civhorizons.puppet.scenario.ScenarioRunner
import net.civhorizons.puppet.ui.ScenarioPage

/**
 * `/scenarios` opens the Scenarios page. `/scenarios list` and `/scenarios run [name]` list them, or run them all or
 * one, and report in chat. `/scenarios reload` loads recompiled scenarios. Operators only, as every command is by
 * default.
 */
class ScenarioCommand(private val scenarios: ScenarioRunner) :
    AbstractPlayerCommand("scenarios", "Run scenario tests") {

    init {
        addSubCommand(ListScenarios(scenarios))
        addSubCommand(RunScenarios(scenarios))
        addSubCommand(ReloadScenarios(scenarios))
    }

    override fun execute(
        context: CommandContext,
        store: Store<EntityStore>,
        ref: Ref<EntityStore>,
        playerRef: PlayerRef,
        world: World,
    ) {
        store.getComponent(ref, Player.getComponentType())?.pageManager
            ?.openCustomPage(ref, store, ScenarioPage(playerRef, scenarios))
    }

    private class ListScenarios(private val scenarios: ScenarioRunner) :
        AbstractPlayerCommand("list", "List the scenarios") {

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val names = scenarios.names
            if (names.isEmpty()) playerRef.sendMessage(Message.raw("There are no scenarios"))
            names.forEach { playerRef.sendMessage(Message.raw("- $it")) }
        }
    }

    private class RunScenarios(private val scenarios: ScenarioRunner) :
        AbstractPlayerCommand("run", "Run every scenario, or the one named") {

        private val nameArg = withOptionalArg("name", "A scenario's name", ArgTypes.GREEDY_STRING)
        private val parallelArg = withOptionalArg("parallel", "How many scenarios run at once", ArgTypes.INTEGER)

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val names = nameArg.get(context)?.let(::listOf) ?: scenarios.names
            val parallel = parallelArg.get(context) ?: 1
            playerRef.sendMessage(Message.raw("Running ${names.size} scenarios..."))
            // Scenarios wait on world threads, so they run on their own
            Thread({
                var done = 0
                val tell = object : RunListener {
                    override fun finished(result: ScenarioResult) {
                        val line = "[${++done}/${names.size}] ${if (result.passed) "PASS" else "FAIL"} ${result.name}"
                        playerRef.sendMessage(Message.raw(line))
                    }
                }
                val reply = runCatching { ScenarioReports.text(scenarios.run(names, parallel, tell), scenarios) }
                    .getOrElse { it.message ?: it.toString() }
                reply.lines().filter { it.isNotBlank() }.forEach { playerRef.sendMessage(Message.raw(it)) }
            }, "Puppet-Scenarios").apply { isDaemon = true }.start()
        }
    }

    private class ReloadScenarios(private val scenarios: ScenarioRunner) :
        AbstractPlayerCommand("reload", "Load recompiled scenarios") {

        override fun execute(
            context: CommandContext,
            store: Store<EntityStore>,
            ref: Ref<EntityStore>,
            playerRef: PlayerRef,
            world: World,
        ) {
            val reply = runCatching { "Reloaded ${scenarios.reload().scenarios} scenarios" }
                .getOrElse { it.message ?: it.toString() }
            playerRef.sendMessage(Message.raw(reply))
        }
    }
}
