package net.civhorizons.puppet.player

import com.hypixel.hytale.codec.ExtraInfo
import com.hypixel.hytale.protocol.packets.interface_.CustomUICommand
import com.hypixel.hytale.protocol.packets.interface_.CustomUICommandType
import com.hypixel.hytale.server.core.Message
import com.hypixel.hytale.server.core.util.MessageUtil
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonString
import java.util.Collections

/**
 * What a page or HUD shows, built from the UI packets the puppet was sent. The server's threads write to it while
 * scenarios read it.
 *
 * @param key what the server calls it: a page's class name, or a HUD's key
 */
sealed class PuppetUi(val key: String?) {

    /**
     * The last value set for each property, by selector such as `#GroupLabel.Text`.
     */
    val values: MutableMap<String, String> = Collections.synchronizedMap(LinkedHashMap())

    /**
     * The text set for [selector], such as `#PageTitle`, with any JSON quoting removed.
     */
    fun text(selector: String): String? = values["$selector.Text"]?.removeSurrounding("\"")

    /**
     * Whether the element at [selector] is shown: true unless it was hidden.
     */
    fun isVisible(selector: String): Boolean = values["$selector.Visible"] != "false"

    /**
     * [values] as they are now, safe to go through while more arrive.
     */
    fun snapshot(): Map<String, String> = synchronized(values) { LinkedHashMap(values) }

    internal fun apply(commands: Array<CustomUICommand>?) = commands.orEmpty().forEach { command ->
        val selector = command.selector ?: return@forEach
        when (command.type) {
            CustomUICommandType.Set -> values[selector] = decodeValue(command.data)
            // Emptying a list removes what was set and bound on its rows, such as "#List[0] #Name.Text"
            CustomUICommandType.Clear -> forgetInside("$selector[")
            else -> Unit
        }
    }

    protected open fun forgetInside(prefix: String) {
        values.keys.removeIf { it.startsWith(prefix) }
    }

    // A set value is wrapped as {"0": value}; messages are rendered to English text
    private fun decodeValue(data: String?): String {
        val value = data?.let { runCatching { BsonDocument.parse(it)["0"] }.getOrNull() }
        return when {
            value == null -> data.orEmpty()
            value is BsonString -> value.value
            value is BsonBoolean -> value.value.toString()
            value.isInt32 || value.isInt64 -> value.asNumber().longValue().toString()
            value.isNumber -> value.asNumber().doubleValue().toString()
            value.isDocument -> runCatching {
                val message = Message.CODEC.decode(value, ExtraInfo.THREAD_LOCAL.get())
                MessageUtil.formatMessageToPlainString(message.formattedMessage)
            }.getOrNull() ?: value.toString()
            else -> value.toString()
        }
    }
}

/**
 * What the puppet's open page shows.
 */
class PuppetPage(key: String?) : PuppetUi(key) {

    /**
     * The event data bound to each selector, as JSON.
     */
    val bindings: Map<String, String> get() = synchronized(bound) { LinkedHashMap(bound) }

    private val bound = LinkedHashMap<String, String>()

    internal fun bind(selector: String, data: String) = synchronized(bound) { bound[selector] = data }

    /**
     * Whether clicking [selector] sends anything.
     */
    fun isBound(selector: String): Boolean = selector in bindings

    /**
     * The selectors bound to send data containing [text], such as an id, in page order.
     */
    fun boundTo(text: String): List<String> = bindings.filterValues { text in it }.keys.toList()

    override fun forgetInside(prefix: String) {
        super.forgetInside(prefix)
        synchronized(bound) { bound.keys.removeIf { it.startsWith(prefix) } }
    }
}

/**
 * What one of the puppet's custom HUDs shows.
 */
class PuppetHud(key: String) : PuppetUi(key)
