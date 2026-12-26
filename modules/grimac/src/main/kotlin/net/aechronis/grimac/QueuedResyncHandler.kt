package net.aechronis.grimac

import ac.grim.grimac.GrimAPI
import ac.grim.grimac.api.handler.ResyncHandler
import ac.grim.grimac.player.GrimPlayer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.CoordConversion
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import net.minestom.server.network.packet.server.play.AcknowledgeBlockChangePacket
import net.minestom.server.network.packet.server.play.BlockChangePacket
import net.minestom.server.network.packet.server.play.MultiBlockChangePacket

/**
 * Sends the same block corrections as Grim's default handler, but queues them with the tick's other packets.
 * The default handler makes the tick thread wait for the player's event loop once per chunk section.
 */
internal class QueuedResyncHandler(
    private val grim: GrimPlayer,
) : ResyncHandler {
    override fun resync(
        minBlockX: Int,
        minBlockY: Int,
        minBlockZ: Int,
        maxBlockX: Int,
        maxBlockY: Int,
        maxBlockZ: Int,
    ) {
        val chunksX = (minBlockX shr 4)..(maxBlockX shr 4)
        val chunksZ = (minBlockZ shr 4)..(maxBlockZ shr 4)
        val world = grim.compensatedWorld
        if (!chunksX.all { x -> chunksZ.all { z -> world.isChunkLoaded(x, z) } }) return
        onTick(chunksX.first, chunksZ.first) { player, instance ->
            if (!chunksX.all { x -> chunksZ.all { z -> instance.isChunkLoaded(x, z) } }) return@onTick
            val minY = maxOf(world.minHeight, minBlockY)
            val maxY = minOf(world.maxHeight - 1, maxBlockY)
            for (chunkZ in chunksZ) {
                for (chunkX in chunksX) {
                    val chunk = instance.getChunk(chunkX, chunkZ) ?: continue
                    for (section in (minY shr 4)..(maxY shr 4)) {
                        val blocks = ArrayList<Long>()
                        for (z in maxOf(minBlockZ, chunkZ shl 4)..minOf(maxBlockZ, (chunkZ shl 4) + 15)) {
                            for (x in maxOf(minBlockX, chunkX shl 4)..minOf(maxBlockX, (chunkX shl 4) + 15)) {
                                for (y in maxOf(minY, section shl 4)..minOf(maxY, (section shl 4) + 15)) {
                                    val state = chunk.getBlock(x and 15, y, z and 15).stateId().toLong()
                                    blocks += CoordConversion.encodeSectionBlockChange(x and 15, y and 15, z and 15, state)
                                }
                            }
                        }
                        player.sendPacket(MultiBlockChangePacket(chunkX, section, chunkZ, blocks.toLongArray()))
                    }
                }
            }
        }
    }

    override fun resyncPosition(
        x: Int,
        y: Int,
        z: Int,
        sequence: Int,
    ) {
        if (!grim.compensatedWorld.isChunkLoaded(x shr 4, z shr 4)) return
        val position = BlockVec(x, y, z)
        onTick(x shr 4, z shr 4) { player, instance ->
            if (!player.isOnline || player.position.distanceSquared(position) >= MAX_DISTANCE_SQUARED) return@onTick
            val chunk = instance.getChunk(x shr 4, z shr 4) ?: return@onTick
            player.sendPacket(BlockChangePacket(position, chunk.getBlock(x and 15, y, z and 15)))
            // The client keeps its own prediction until the sequence is acknowledged.
            player.sendPacket(AcknowledgeBlockChangePacket(sequence))
        }
    }

    private fun onTick(
        chunkX: Int,
        chunkZ: Int,
        action: (Player, Instance) -> Unit,
    ) {
        val platform = grim.platformPlayer ?: return
        val player = platform.native as? Player ?: return
        val instance = player.instance ?: return
        GrimAPI.INSTANCE.scheduler.regionScheduler.execute(GrimAPI.INSTANCE.grimPlugin, platform.world, chunkX, chunkZ) {
            if (player.instance === instance && grim.setbackTeleportUtil.hasAcceptedSpawnTeleport) action(player, instance)
        }
    }

    private companion object {
        const val MAX_DISTANCE_SQUARED = 64.0 * 64.0
    }
}
