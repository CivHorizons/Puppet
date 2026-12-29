package net.civhorizons.puppet.player

import com.hypixel.hytale.math.util.ChunkUtil
import com.hypixel.hytale.protocol.packets.worldmap.MapMarker
import com.hypixel.hytale.protocol.packets.worldmap.UpdateWorldMap
import com.hypixel.hytale.server.core.util.MessageUtil
import org.joml.Vector3d
import java.util.concurrent.ConcurrentHashMap

/**
 * What the puppet's world map shows, built from the map packets it was sent. The compass shows the same markers.
 */
class PuppetMap {

    private val shown = ConcurrentHashMap<String, PuppetMarker>()

    // When each map chunk's picture last arrived, by chunk index
    private val pictures = ConcurrentHashMap<Long, Long>()

    /**
     * The markers on the map now, by id.
     */
    val markers: Map<String, PuppetMarker> get() = shown.toMap()

    /**
     * How many chunks the map has a picture of.
     */
    val chunkCount: Int get() = pictures.size

    /**
     * When the picture of the chunk over the block at [x], [z] last arrived, in epoch milliseconds, or null if the
     * map has none.
     */
    fun pictureAt(x: Int, z: Int): Long? = pictures[ChunkUtil.indexChunkFromBlock(x, z)]

    internal fun update(packet: UpdateWorldMap) {
        val now = System.currentTimeMillis()
        packet.chunks.orEmpty().forEach {
            val index = ChunkUtil.indexChunk(it.chunkX, it.chunkZ)
            // One without a picture is out of view, and is taken off the map
            if (it.image == null) pictures.remove(index) else pictures[index] = now
        }
        packet.removedMarkers.orEmpty().forEach(shown::remove)
        packet.addedMarkers.orEmpty().forEach { shown[it.id] = PuppetMarker.of(it) }
    }

    internal fun clear() {
        shown.clear()
        pictures.clear()
    }
}

/**
 * A marker on a puppet's map and compass.
 *
 * @param name what it is labelled with, as English text
 * @param image the marker's picture
 * @param position where it was when last sent. Small movements are only sent now and then.
 */
data class PuppetMarker(val id: String, val name: String, val image: String, val position: Vector3d) {
    internal companion object {
        fun of(marker: MapMarker) = PuppetMarker(
            id = marker.id,
            name = marker.name?.let(MessageUtil::formatMessageToPlainString).orEmpty(),
            image = marker.markerImage,
            position = marker.transform.position?.let { Vector3d(it.x, it.y, it.z) } ?: Vector3d(),
        )
    }
}
