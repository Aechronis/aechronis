package net.aechronis.nodes.objects

import net.aechronis.nodes.Nodes
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockEntityType
import net.minestom.server.network.packet.server.play.BlockChangePacket
import net.minestom.server.network.packet.server.play.BlockEntityDataPacket
import net.minestom.server.utils.block.BlockUtils
import kotlin.math.abs

/** Owned by the production task, including its shutdown cleanup. */
internal object ActiveBuildingPresentation {
    private const val BAR_RANGE_SQUARED = 32.0 * 32.0
    private const val FACTORY_BEAM_LEAD_MS = 60 * 60_000L
    private val markers = mutableMapOf<ActiveBuilding, Marker>()

    private class Marker(building: ActiveBuilding, val instance: Instance) {
        val bar = BossBar.bossBar(Component.empty(), 0f, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS)
        private val barViewers = mutableSetOf<Player>()
        private val beamViewers = mutableSetOf<Player>()
        private var beam = beamBlocks(building, instance)

        private fun showBeam(player: Player) {
            for ((position, block) in beam) {
                player.sendPacket(BlockChangePacket(position, block))
                if (block == Block.TEST_INSTANCE_BLOCK) {
                    player.sendPacket(BlockEntityDataPacket(position, BlockEntityType.TEST_INSTANCE_BLOCK, BEAM_DATA))
                }
            }
        }

        private fun restoreBeam(player: Player) {
            if (!player.isOnline || player.instance !== instance) return
            for (position in beam.keys) {
                if (instance.getChunk(Math.floorDiv(position.blockX(), 16), Math.floorDiv(position.blockZ(), 16))?.isLoaded != true) continue
                val original = instance.getBlock(position)
                player.sendPacket(BlockChangePacket(position, original))
                original.registry()?.blockEntityType()?.let { type ->
                    player.sendPacket(BlockEntityDataPacket(position, type, BlockUtils.extractClientNbt(original)))
                }
            }
        }

        fun update(building: ActiveBuilding, production: ActiveBuilding.Production, nearby: Set<Player>, inView: Set<Player>, now: Long) {
            val percent = production.progress(now)
            bar.name(building.displayName.append(Component.text(" • $percent%")))
            bar.progress(((now - production.startedAt).toDouble() / Nodes.config.activeBuildingDurationMs).coerceIn(0.0, 1.0).toFloat())
            for (player in barViewers - nearby) player.hideBossBar(bar)
            for (player in nearby - barViewers) player.showBossBar(bar)
            // a factory's beam only shows in the last hour before it drops
            val tooEarly = building.definition?.automatic == true && production.endsAt - now > FACTORY_BEAM_LEAD_MS
            val viewers = if (tooEarly) emptySet() else inView
            (beamViewers - viewers).forEach(::restoreBeam)
            val blocks = beamBlocks(building, instance)
            if (blocks != beam) {
                (beamViewers intersect viewers).forEach(::restoreBeam)
                beam = blocks
            }
            // Refresh after chunk resends or terrain edits that replace the client-only block.
            viewers.forEach(::showBeam)
            barViewers.clear()
            barViewers.addAll(nearby)
            beamViewers.clear()
            beamViewers.addAll(viewers)
        }

        fun close() {
            barViewers.forEach { it.hideBossBar(bar) }
            beamViewers.forEach(::restoreBeam)
            barViewers.clear()
            beamViewers.clear()
        }
    }

    // A finished, error-free client test instance gives a green native beacon beam.
    // Zero size prevents a structure outline; no test identifier is supplied.
    private val BEAM_DATA = CompoundBinaryTag.builder().put(
        "data",
        CompoundBinaryTag.builder()
            .putIntArray("size", intArrayOf(0, 0, 0))
            .putString("rotation", "none")
            .putBoolean("ignore_entities", true)
            .putString("status", "finished")
            .build(),
    ).build()

    /** The client-only blocks that draw this building's beam. */
    private fun beamBlocks(building: ActiveBuilding, instance: Instance): Map<BlockVec, Block> {
        val minY = instance.cachedDimensionType.minY()
        val maxY = instance.cachedDimensionType.maxY() - 1
        val x = building.position.blockX()
        val z = building.position.blockZ()
        val color = building.definition?.beamGlass
        // A beacon beam stops at the first opaque block, so a colored one starts at the top of the column, above any roof.
        val startY = if (color == null) building.position.blockY().coerceAtMost(maxY) else maxY
        val top = (startY downTo minY + 1).firstOrNull { instance.getBlock(x, it, z).solid() } ?: return emptyMap()
        // Bury the client-only block below the surface so the beam emerges from the ground.
        if (color == null) return mapOf(BlockVec(x, top - 1, z) to Block.TEST_INSTANCE_BLOCK)

        // the client mixes each further pane into the color above it, so a dark pane darkens the beam
        val panes =
            when (building.tier) {
                1 -> listOf(color)
                2 -> listOf(color, Block.GRAY_STAINED_GLASS)
                else -> listOf(color, Block.BLACK_STAINED_GLASS)
            }
        val beaconY = top - panes.size
        if (beaconY <= minY) return emptyMap()
        return buildMap {
            for (dx in -1..1) {
                for (dz in -1..1) put(BlockVec(x + dx, beaconY - 1, z + dz), Block.IRON_BLOCK)
            }
            put(BlockVec(x, beaconY, z), Block.BEACON)
            panes.forEachIndexed { i, pane -> put(BlockVec(x, beaconY + 1 + i, z), pane) }
        }
    }

    fun refresh(buildings: List<ActiveBuilding>, now: Long) {
        val visible = mutableSetOf<ActiveBuilding>()
        for (building in buildings) {
            val production = building.production ?: continue
            val instance = MinecraftServer.getInstanceManager().instances.firstOrNull { it.getDimensionName() == building.world } ?: continue
            val nearby = instance.players.filterTo(mutableSetOf()) { it.position.distanceSquared(building.outputPosition) <= BAR_RANGE_SQUARED }
            // The client draws the beam as far as it has chunks, so everyone who was sent this chunk gets it.
            val inView = instance.players.filterTo(mutableSetOf()) {
                val range = it.effectiveViewDistance()
                abs(it.position.chunkX() - building.chunkX) <= range && abs(it.position.chunkZ() - building.chunkZ) <= range
            }
            if ((nearby.isEmpty() && inView.isEmpty()) || instance.getChunk(building.chunkX, building.chunkZ)?.isLoaded != true) continue
            visible.add(building)
            if (markers[building]?.instance?.let { it !== instance } == true) markers.remove(building)?.close()
            markers.getOrPut(building) { Marker(building, instance) }.update(building, production, nearby, inView, now)
        }
        for (building in markers.keys.toList()) {
            if (building !in visible) markers.remove(building)?.close()
        }
    }

    fun clear() {
        markers.values.forEach { it.close() }
        markers.clear()
    }
}
