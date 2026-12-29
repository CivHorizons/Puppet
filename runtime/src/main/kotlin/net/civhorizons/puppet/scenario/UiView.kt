package net.civhorizons.puppet.scenario

import net.civhorizons.puppet.player.PuppetUi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Something on an [Actor]'s screen, read as it changes: each read sees it as it is now. The `expect` steps wait, since
 * it fills in over several updates.
 *
 * @param what what to call it in the scenario's steps
 */
sealed class UiView(
    protected val actor: Actor,
    internal val scenario: PuppetScenarioContext,
    private val what: String,
) {

    /**
     * It as it is now, or null if it isn't on screen.
     */
    abstract val current: PuppetUi?

    /**
     * The text shown at [selector], such as `#Title`, or null if none is set.
     */
    fun text(selector: String): String? = current?.text(selector)

    /**
     * The last value set for [property], such as `#Bar.Value`, or null if none is set.
     */
    fun value(property: String): String? = current?.values?.get(property)

    fun isVisible(selector: String): Boolean = current?.isVisible(selector) ?: false

    /**
     * Expect [selector] to show [text].
     */
    fun expectText(selector: String, text: String, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name}'s $what shows \"$text\" at $selector",
        within,
        explain = { explainText(selector) },
    ) { text(selector) == text }

    /**
     * Expect the text at [selector] to contain [text].
     */
    fun expectTextContaining(selector: String, text: String, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name}'s $what shows something with \"$text\" at $selector",
        within,
        explain = { explainText(selector) },
    ) { text(selector)?.contains(text) == true }

    /**
     * Expect [selector] to be shown, or hidden.
     */
    fun expectShown(selector: String, shown: Boolean = true, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name} ${if (shown) "sees" else "doesn't see"} $selector",
        within,
        explain = { if (current == null) "There is no $what" else "It is ${if (shown) "hidden" else "shown"}" },
    ) { current != null && isVisible(selector) == shown }

    private fun explainText(selector: String) = "It shows ${text(selector)?.let { "\"$it\"" } ?: "nothing"}"
}

/**
 * The custom HUD an [Actor] has under [key], read as it changes.
 */
class HudView internal constructor(actor: Actor, scenario: PuppetScenarioContext, val key: String) :
    UiView(actor, scenario, "HUD $key") {

    override val current get() = actor.puppet.huds[key]

    val isShown: Boolean get() = current != null

    override fun toString() = "${actor.name}'s HUD $key"
}
