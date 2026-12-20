package net.civhorizons.puppet.player

import com.hypixel.hytale.protocol.FormattedMessage
import com.hypixel.hytale.protocol.NetworkChannel
import com.hypixel.hytale.protocol.packets.connection.QuicApplicationErrorCode
import com.hypixel.hytale.protocol.ToClientPacket
import com.hypixel.hytale.protocol.io.ChannelConnection
import com.hypixel.hytale.protocol.io.ConnectionHandler
import com.hypixel.hytale.protocol.io.PacketStatsRecorder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.function.BiConsumer
import java.util.function.BooleanSupplier
import java.util.logging.Level

/**
 * The connection of a [Puppet]: a client with no socket. Packets the server sends are handed to [onPacket], and
 * packets the puppet sends go straight to the server's handler.
 *
 * It never times out, so the server's connection deadlines are ignored.
 */
@Suppress("TooManyFunctions") // One per ChannelConnection method
class PuppetConnection(
    private val name: String,
    private val onPacket: (ToClientPacket) -> Unit,
    private val onClosed: () -> Unit,
) : ChannelConnection {

    @Volatile
    private var handler: ConnectionHandler? = null

    @Volatile
    private var active = true

    /**
     * Send [packet] to the server, as the client would.
     */
    fun send(packet: com.hypixel.hytale.protocol.ToServerPacket) {
        if (active) handler?.handle(packet)
    }

    /**
     * Close the connection the way a client leaving does, so the server removes the player.
     */
    fun close() {
        if (!active) return
        active = false
        handler?.closed(null)
        onClosed()
    }

    override fun write(packet: ToClientPacket) = onPacket(packet)

    override fun writeAndFlush(packet: ToClientPacket) = onPacket(packet)

    override fun write(packets: Array<out ToClientPacket>) = packets.forEach(onPacket)

    override fun writeAndFlush(packets: Array<out ToClientPacket>) = packets.forEach(onPacket)

    override fun flush() = Unit

    override fun isActive(): Boolean = active

    override fun isWritable(): Boolean = active

    override fun remoteAddress(): SocketAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), 0)

    override fun formatRemoteAddress(): String = "puppet:$name"

    override fun disconnect(message: FormattedMessage) = close()

    override fun getPacketStatsRecorder(): PacketStatsRecorder? = null

    override fun getSniHostname(): String? = null

    override fun isFromSameOrigin(other: ChannelConnection?): Boolean = other === this

    override fun execute(runnable: Runnable) = runnable.run()

    override fun getClientCertificate(): X509Certificate? = null

    override fun initTimeoutContext(stage: String, identifier: String) = Unit

    override fun updateTimeoutContext(stage: String, identifier: String) = Unit

    override fun updateTimeoutContext(stage: String) = Unit

    override fun setPacketTimeout(timeout: Duration) = Unit

    override fun clearPacketTimeout() = Unit

    override fun setStageTimeout(
        stage: String,
        timeout: Duration,
        condition: BooleanSupplier,
        onTimeout: Runnable,
    ) = Unit

    override fun clearStageTimeout() = Unit

    override fun logConnectionTimings(message: String, level: Level) = Unit

    // Every stream is this same connection
    override fun setupAuxiliaryChannels(
        handler: ConnectionHandler,
        onChannelReady: BiConsumer<NetworkChannel, ChannelConnection>,
    ): CompletableFuture<Void> {
        NetworkChannel.VALUES.filter { it != NetworkChannel.Default }.forEach { onChannelReady.accept(it, this) }
        return CompletableFuture.completedFuture(null)
    }

    override fun setChannelHandler(handler: ConnectionHandler) {
        val old = this.handler
        old?.unregistered(handler)
        this.handler = handler
        handler.registered(old)
    }

    override fun closeConnection() = close()

    override fun closeApplicationConnection() = close()

    override fun closeApplicationConnection(errorCode: QuicApplicationErrorCode) = close()

    override fun closeApplicationConnection(errorCode: QuicApplicationErrorCode, reason: FormattedMessage) = close()

    override fun updateStreamPriority(urgency: Int, incremental: Boolean) = Unit
}
