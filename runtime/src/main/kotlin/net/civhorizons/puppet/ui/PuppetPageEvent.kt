package net.civhorizons.puppet.ui

import com.hypixel.hytale.codec.Codec
import com.hypixel.hytale.codec.KeyedCodec
import com.hypixel.hytale.codec.builder.BuilderCodec
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType
import com.hypixel.hytale.server.core.ui.builder.EventData
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder

/**
 * What a click on a Puppet page sends.
 *
 * - [action]: what was clicked
 * - [target]: the row it was clicked on, such as a puppet's name
 * - [value]: a captured UI value, such as the text of a field
 */
class PuppetPageEvent {
    var action: String = ""
    var target: String? = null
    var value: String? = null

    companion object {
        private const val ACTION = "Action"
        private const val TARGET = "Target"
        private const val VALUE = "@Value"

        val CODEC: BuilderCodec<PuppetPageEvent> = BuilderCodec.builder(PuppetPageEvent::class.java, ::PuppetPageEvent)
            .append(KeyedCodec(ACTION, Codec.STRING), { event, action -> event.action = action }, { it.action }).add()
            .append(KeyedCodec(TARGET, Codec.STRING), { event, target -> event.target = target }, { it.target }).add()
            .append(KeyedCodec(VALUE, Codec.STRING), { event, value -> event.value = value }, { it.value }).add()
            .build()

        /**
         * Send a [PuppetPageEvent] when the element at [selector] is clicked, with the value at [capture], such as
         * `#NameInput.Value`.
         */
        fun UIEventBuilder.bindAction(
            selector: String,
            action: String,
            target: String? = null,
            capture: String? = null,
        ) {
            val data = EventData.of(ACTION, action)
            if (target != null) data.append(TARGET, target)
            if (capture != null) data.append(VALUE, capture)
            addEventBinding(CustomUIEventBindingType.Activating, selector, data, false)
        }
    }
}
