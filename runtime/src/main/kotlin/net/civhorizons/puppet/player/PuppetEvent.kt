package net.civhorizons.puppet.player

/**
 * Something the server sent a puppet, as a test reads it.
 *
 * @param at epoch milliseconds when it arrived
 * @param key the chat message's translation key, or the page's class name
 * @param text the chat message as English text, or what happened to the page
 */
data class PuppetEvent(val at: Long, val kind: Kind, val key: String?, val text: String) {
    enum class Kind {
        CHAT,
        PAGE_OPENED,
        PAGE_UPDATED,
        PAGE_CLOSED,
        DISCONNECTED,
    }

    override fun toString(): String = "$kind ${key ?: ""} $text".trim()
}

/**
 * What the puppet's open page shows, built from the page packets it was sent.
 *
 * @param key the page's class name
 * @param values the last value set for each property, by selector such as `#GroupLabel.Text`
 * @param bindings the event data bound to each selector, as JSON
 */
class PuppetPage(val key: String?) {
    val values = LinkedHashMap<String, String>()
    val bindings = LinkedHashMap<String, String>()

    /**
     * The text set for [selector], such as `#PageTitle`, with any JSON quoting removed.
     */
    fun text(selector: String): String? = values["$selector.Text"]?.let(::unquote)

    /**
     * Whether the element at [selector] is shown: true unless the page hid it.
     */
    fun isVisible(selector: String): Boolean = values["$selector.Visible"] != "false"

    /**
     * Whether clicking [selector] sends anything.
     */
    fun isBound(selector: String): Boolean = selector in bindings

    /**
     * The selectors bound to send data containing [text], such as an id, in page order.
     */
    fun boundTo(text: String): List<String> = bindings.filterValues { text in it }.keys.toList()

    private fun unquote(value: String): String = value.removeSurrounding("\"")
}
