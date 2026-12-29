package net.civhorizons.puppet.player

/**
 * Something the server sent a puppet, as a test reads it.
 *
 * @param at epoch milliseconds when it arrived
 * @param key the translation key of a chat message, notification or title, the page's class name, or the HUD's key
 * @param text the message as English text, or what happened to the page
 * @param secondary the smaller text of a notification or title, if it has any
 * @param tag what a notification is tagged with. The client replaces one still on screen with the next of the same tag.
 * @param style the name of a notification's or title's style
 */
data class PuppetEvent(
    val at: Long,
    val kind: Kind,
    val key: String?,
    val text: String,
    val secondary: String? = null,
    val tag: String? = null,
    val style: String? = null,
) {
    enum class Kind {
        CHAT,
        NOTIFICATION,
        TITLE_SHOWN,
        TITLE_HIDDEN,

        // Shown from scratch, not each update to it
        HUD_SHOWN,
        HUD_REMOVED,
        PAGE_OPENED,
        PAGE_UPDATED,
        PAGE_CLOSED,
        DISCONNECTED,
    }

    override fun toString(): String =
        listOfNotNull(kind.name, key, text, secondary?.let { "($it)" }).filter { it.isNotEmpty() }.joinToString(" ")
}
