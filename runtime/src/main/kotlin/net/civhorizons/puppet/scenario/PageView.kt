package net.civhorizons.puppet.scenario

import net.civhorizons.puppet.player.PuppetPage
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The page an [Actor] has open, read as it changes: each read sees the page as it is now. The `expect` steps wait,
 * since a page fills in over several updates.
 */
@Suppress("TooManyFunctions")
class PageView internal constructor(private val actor: Actor, private val scenario: PuppetScenarioContext) {

    /**
     * The page as it is now, or null if none is open.
     */
    val current: PuppetPage? get() = actor.puppet.page

    /**
     * The open page's class name.
     */
    val key: String? get() = current?.key

    val isOpen: Boolean get() = current != null

    /**
     * The text shown at [selector], such as `#Title`, or null if none is set.
     */
    fun text(selector: String): String? = current?.text(selector)

    fun isVisible(selector: String): Boolean = current?.isVisible(selector) ?: false

    /**
     * The event data bound to each clickable selector, as JSON.
     */
    val bindings: Map<String, String> get() = current?.bindings?.toMap().orEmpty()

    /**
     * The selectors whose click carries [text], such as a group's UUID.
     */
    fun boundTo(text: String): List<String> = current?.boundTo(text).orEmpty()

    /**
     * Wait until a selector starting with [prefix] and ending with [suffix] is bound to [id], as a page does once it
     * has been built with it.
     *
     * @return that selector
     */
    fun selectorFor(id: String, prefix: String = "", suffix: String = "", within: Duration = 2.seconds): String {
        var found: String? = null
        scenario.eventually(
            "${actor.name}'s page has $prefix...$suffix for $id",
            within,
            explain = { "Bound on $key: ${bindings.keys}" },
        ) {
            found = boundTo(id).firstOrNull { it.startsWith(prefix) && it.endsWith(suffix) }
            found != null
        }
        return checkNotNull(found)
    }

    /**
     * Expect [selector] to show [text].
     */
    fun expectText(selector: String, text: String, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name}'s page shows \"$text\" at $selector",
        within,
        explain = { "It shows ${text(selector)?.let { "\"$it\"" } ?: "nothing"}" },
    ) { text(selector) == text }

    /**
     * Expect the text at [selector] to contain [text].
     */
    fun expectTextContaining(selector: String, text: String, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name}'s page shows something with \"$text\" at $selector",
        within,
        explain = { "It shows ${text(selector)?.let { "\"$it\"" } ?: "nothing"}" },
    ) { text(selector)?.contains(text) == true }

    /**
     * Expect [selector] to be shown, or hidden.
     */
    fun expectShown(selector: String, shown: Boolean = true, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name} ${if (shown) "sees" else "doesn't see"} $selector",
        within,
        explain = { if (current == null) "No page is open" else "It is ${if (shown) "hidden" else "shown"}" },
    ) { current != null && isVisible(selector) == shown }

    /**
     * Expect [selector] to be clickable.
     */
    fun expectClickable(selector: String, within: Duration = 2.seconds) = scenario.eventually(
        "${actor.name} can click $selector",
        within,
        explain = { "Bound on $key: ${bindings.keys}" },
    ) { selector in bindings }

    /**
     * Expect nothing on the page to be bound to [id], such as a group the actor mustn't be able to act on.
     */
    fun expectNothingBoundTo(id: String) = scenario.expect("${actor.name}'s page offers nothing for $id") {
        val bound = boundTo(id)
        if (bound.isNotEmpty()) scenario.fail("It can click $bound")
    }

    /**
     * Click [selector], filling in [value] if the click captures one.
     */
    fun click(selector: String, value: String? = null) = actor.click(selector, value)

    override fun toString() = "${actor.name}'s page ${key ?: "(none)"}"
}
