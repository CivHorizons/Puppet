package net.civhorizons.puppet.ui

import com.hypixel.hytale.component.Ref
import com.hypixel.hytale.component.Store
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime
import com.hypixel.hytale.server.core.HytaleServer
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.entity.entities.Player
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder
import com.hypixel.hytale.server.core.universe.PlayerRef
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore
import net.civhorizons.puppet.PuppetPlugin
import net.civhorizons.puppet.scenario.ScenarioProgress
import net.civhorizons.puppet.scenario.ScenarioProgress.State
import net.civhorizons.puppet.scenario.ScenarioResult
import net.civhorizons.puppet.scenario.ScenarioRunner
import net.civhorizons.puppet.scenario.StepResult
import net.civhorizons.puppet.ui.PuppetPageEvent.Companion.bindAction
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The `/scenarios` page: every scenario, grouped by suite, with how it did in the current or last run. Runs all of
 * them, the failed ones or one, stops a run, and shows the selected scenario's steps as they happen.
 */
@Suppress("TooManyFunctions")
class ScenarioPage(playerRef: PlayerRef, private val runner: ScenarioRunner) :
    InteractiveCustomUIPage<PuppetPageEvent>(playerRef, CustomPageLifetime.CanDismiss, PuppetPageEvent.CODEC) {

    private var selected: String? = null
    private var status: String? = null

    // How many scenarios a run started here runs at once, kept as typed so a rebuild doesn't lose it
    private var parallelText = "1"

    // What the page shows, to send only what changed
    private val shown = HashMap<String, Any>()
    private var shownSteps: List<Any?> = emptyList()

    // Where each scenario's row is, by name
    private val rowOf = HashMap<String, String>()

    private var ticker: ScheduledFuture<*>? = null

    // The scenarios as last loaded when the page was built; a reload rebuilds the list
    private var shownGeneration = -1

    override fun build(
        ref: Ref<EntityStore>,
        commands: UICommandBuilder,
        events: UIEventBuilder,
        store: Store<EntityStore>,
    ) {
        shown.clear()
        shownSteps = emptyList()
        commands.append(PAGE)
        commands.set("#PageTitle.Text", "Scenarios")
        renderStatus(commands)

        commands.set("#ParallelLabel.Text", "At once (1 to ${ScenarioRunner.MAX_PARALLEL})")
        commands.set("#ParallelInput.Value", parallelText)
        commands.set("#RunAllButton.Text", "Run all")
        events.bindAction("#RunAllButton", RUN_ALL, capture = PARALLEL_VALUE)
        commands.set("#RunFailedButton.Text", "Run failed")
        events.bindAction("#RunFailedButton", RUN_FAILED, capture = PARALLEL_VALUE)
        commands.set("#StopButton.Text", "Stop")
        events.bindAction("#StopButton", STOP)
        commands.set("#ReloadButton.Text", "Reload")
        commands.set("#ReloadButton.Visible", runner.reloadable)
        events.bindAction("#ReloadButton", RELOAD)
        shownGeneration = runner.generation

        buildList(commands, events)
        buildSelected(commands, events)
        update(commands)
        startTicking()
    }

    private fun buildList(commands: UICommandBuilder, events: UIEventBuilder) {
        rowOf.clear()
        var row = 0
        var suite: String? = null
        for (progress in runner.progress) {
            if (progress.suite != suite) {
                suite = progress.suite
                commands.append("#ScenarioList", SUITE_HEADER)
                commands.set("#ScenarioList[$row].Text", suite)
                row++
            }
            val selector = "#ScenarioList[$row]"
            commands.append("#ScenarioList", SCENARIO_ROW)
            commands.set("$selector #Name.Text", progress.name)
            commands.set("$selector #Passed.Text", "PASS")
            commands.set("$selector #Failed.Text", "FAIL")
            commands.set("$selector #Running.Text", "RUN")
            commands.set("$selector #Idle.Text", "-")
            commands.set("$selector #Marker.Visible", progress.name == selected)
            events.bindAction(selector, SELECT, progress.name)
            rowOf[progress.name] = selector
            row++
        }
    }

    private fun buildSelected(commands: UICommandBuilder, events: UIEventBuilder) {
        val progress = selectedProgress()
        commands.set("#Hint.Visible", progress == null)
        commands.set("#Hint.Text", "Pick a scenario to see its steps.")
        commands.set("#Selected.Visible", progress != null)
        if (progress == null) return

        commands.set("#ScenarioName.Text", progress.name)
        commands.set("#RunOneButton.Text", "Run this one")
        events.bindAction("#RunOneButton", RUN_ONE, progress.name, PARALLEL_VALUE)
        commands.set("#StepsHeader.Text", "Steps")
        commands.set("#NoSteps.Text", "Not run yet")
    }

    // --- Keeping it up to date ---

    /**
     * Bring everything that changes during a run up to date: the summary, buttons, every row's state, and the
     * selected scenario's steps.
     */
    private fun update(commands: UICommandBuilder): Boolean {
        val all = runner.progress
        val running = runner.isRunning
        var changed = commands.put("#Summary.Text", summary(all, running))
        changed = commands.put("#RunAllButton.Disabled", running) || changed
        changed = commands.put("#RunFailedButton.Disabled", running || all.none { it.state == State.FAILED }) || changed
        changed = commands.put("#StopButton.Disabled", !running) || changed
        changed = commands.put("#ReloadButton.Disabled", running) || changed
        all.forEach { changed = updateRow(it, commands) || changed }

        val progress = selectedProgress() ?: return changed
        changed = commands.put("#RunOneButton.Disabled", running) || changed
        changed = commands.put("#ScenarioDetail.Text", "${progress.suite}: ${detail(progress)}") || changed
        val steps = progress.steps
        val current = progress.currentStep
        val signature = steps.map { it.description to it.failure } + current
        if (signature != shownSteps) {
            shownSteps = signature
            buildSteps(steps, current, commands)
            changed = true
        }
        return changed
    }

    private fun updateRow(progress: ScenarioProgress, commands: UICommandBuilder): Boolean {
        val row = rowOf[progress.name] ?: return false
        val state = progress.state
        var changed = commands.put("$row #Passed.Visible", state == State.PASSED)
        changed = commands.put("$row #Failed.Visible", state == State.FAILED) || changed
        changed = commands.put("$row #Running.Visible", state == State.RUNNING) || changed
        changed = commands.put("$row #Idle.Visible", state !in SHOWN_STATES) || changed
        return commands.put("$row #Detail.Text", detail(progress)) || changed
    }

    // Rows have no bindings, so the list can be rebuilt in an update
    private fun buildSteps(steps: List<StepResult>, current: String?, commands: UICommandBuilder) {
        commands.clear("#StepList")
        commands.set("#NoSteps.Visible", steps.isEmpty() && current == null)
        steps.forEachIndexed { i, step ->
            val row = "#StepList[$i]"
            commands.append("#StepList", STEP_ROW)
            commands.set("$row #Ok.Text", "+")
            commands.set("$row #Bad.Text", "x")
            commands.set("$row #Ok.Visible", step.failure == null)
            commands.set("$row #Bad.Visible", step.failure != null)
            commands.set("$row #Text.Text", step.description)
            commands.set("$row #Time.Text", "${step.millis} ms")
            commands.set("$row #Failure.Visible", step.failure != null)
            step.failure?.let { commands.set("$row #Failure.Text", it) }
        }
        if (current != null) {
            val row = "#StepList[${steps.size}]"
            commands.append("#StepList", STEP_ROW)
            commands.set("$row #Now.Text", ">")
            commands.set("$row #Now.Visible", true)
            commands.set("$row #Text.Text", current)
            commands.set("$row #Time.Text", "")
        }
    }

    private fun tick() {
        if (runner.generation != shownGeneration) return rebuild()
        val commands = UICommandBuilder()
        if (update(commands)) sendUpdate(commands, false)
    }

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

    override fun onDismiss(ref: Ref<EntityStore>, store: Store<EntityStore>) {
        stopTicking()
        super.onDismiss(ref, store)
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

    /**
     * Set [selector] to [value] unless the page already shows it.
     *
     * @return whether it was set
     */
    private fun UICommandBuilder.put(selector: String, value: Any): Boolean {
        if (shown.put(selector, value) == value) return false
        when (value) {
            is Boolean -> set(selector, value)
            else -> set(selector, value.toString())
        }
        return true
    }

    // --- Clicks ---

    // A failed action must never break the page. Log it and say so.
    @Suppress("TooGenericExceptionCaught")
    override fun handleDataEvent(ref: Ref<EntityStore>, store: Store<EntityStore>, data: PuppetPageEvent) {
        try {
            when (data.action) {
                SELECT -> {
                    selected = data.target
                    refresh(status)
                }
                RUN_ALL -> start(runner.names, data.value)
                RUN_FAILED -> start(runner.progress.filter { it.state == State.FAILED }.map { it.name }, data.value)
                RUN_ONE -> data.target?.let { start(listOf(it), data.value) }
                STOP -> {
                    runner.cancel()
                    showStatus("Stopping. Running scenarios clean up first.")
                }
                RELOAD -> refresh("Reloaded ${runner.reload().scenarios} scenarios")
            }
        } catch (e: Exception) {
            PuppetPlugin.LOGGER.atSevere().withCause(e).log("Error handling scenario page action %s", data.action)
            showStatus("Failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @Suppress("ReturnCount")
    private fun start(names: List<String>, parallelInput: String?) {
        parallelText = parallelInput?.trim().orEmpty().ifEmpty { parallelText }
        val parallel = parallelText.toIntOrNull()?.takeIf { it in 1..ScenarioRunner.MAX_PARALLEL }
            ?: return showStatus("At once must be a number from 1 to ${ScenarioRunner.MAX_PARALLEL}")
        if (names.isEmpty()) return showStatus("There is nothing to run")
        if (runner.isRunning) return showStatus("Scenarios are already running")
        runner.start(names, parallel) { results -> playerRef.sendMessage(Message.raw(finished(results))) }
        val count = "${names.size} scenario${if (names.size == 1) "" else "s"}"
        showStatus(if (parallel == 1) "Running $count" else "Running $count, $parallel at once")
    }

    // --- Status ---

    private fun refresh(message: String?) {
        status = message
        rebuild()
    }

    // Changes only the status line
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

    private fun selectedProgress(): ScenarioProgress? = runner.progress.find { it.name == selected }

    private fun summary(all: List<ScenarioProgress>, running: Boolean): String {
        val passed = all.count { it.state == State.PASSED }
        val failed = all.count { it.state == State.FAILED }
        val cancelled = all.count { it.state == State.CANCELLED }
        val counts = buildList {
            add("$passed passed")
            add("$failed failed")
            if (cancelled > 0) add("$cancelled cancelled")
        }.joinToString(", ")
        return when {
            running -> {
                val inRun = all.count { it.state != State.NOT_RUN }
                val done = all.count { it.state in DONE_STATES }
                "Running: $done of $inRun done. $counts"
            }
            all.all { it.state == State.NOT_RUN } -> "${all.size} scenarios, not run yet"
            else -> "Last run: $counts"
        }
    }

    private fun detail(progress: ScenarioProgress): String = when (progress.state) {
        State.NOT_RUN -> "not run"
        State.QUEUED -> "waiting"
        State.RUNNING -> {
            val seconds = (System.currentTimeMillis() - progress.startedAt) / MILLIS_PER_SECOND
            "running for ${seconds}s: ${progress.currentStep ?: "starting"}"
        }
        State.PASSED -> "passed in ${seconds(progress.result)}"
        State.FAILED -> "failed at ${progress.result?.failure?.description ?: "?"}"
        State.CANCELLED -> "cancelled"
    }

    private fun seconds(result: ScenarioResult?): String =
        "%.1fs".format((result?.millis ?: 0) / MILLIS_PER_SECOND.toDouble())

    private fun finished(results: List<ScenarioResult>): String {
        val failed = results.count { !it.passed }
        return "Scenarios finished: ${results.size - failed} passed, $failed failed or cancelled"
    }

    private companion object {
        const val PAGE = "Pages/Puppet/ScenarioPage.ui"
        const val SUITE_HEADER = "Pages/Puppet/SuiteHeader.ui"
        const val SCENARIO_ROW = "Pages/Puppet/ScenarioRow.ui"
        const val STEP_ROW = "Pages/Puppet/StepRow.ui"

        const val SELECT = "Select"
        const val RUN_ALL = "RunAll"
        const val RUN_FAILED = "RunFailed"
        const val RUN_ONE = "RunOne"
        const val STOP = "Stop"
        const val RELOAD = "Reload"

        const val PARALLEL_VALUE = "#ParallelInput.Value"

        const val TICK_MS = 500L
        const val MILLIS_PER_SECOND = 1000L

        val SHOWN_STATES = setOf(State.PASSED, State.FAILED, State.RUNNING)
        val DONE_STATES = setOf(State.PASSED, State.FAILED, State.CANCELLED)
    }
}
