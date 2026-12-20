package net.aechronis.combat.tasks

import net.aechronis.combat.objects.ShulkerHitbox
import net.aechronis.combat.objects.VehicleRegistry
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal class VehicleCollisionIndex {
    data class Bounds(
        val minX: Double,
        val minY: Double,
        val minZ: Double,
        val maxX: Double,
        val maxY: Double,
        val maxZ: Double,
    )

    private val buckets = HashMap<Instance, HashMap<Long, MutableList<Player>>>()
    private val candidateQueries = HashMap<Player, Long>()
    private var query = 0L

    fun rebuild(players: Collection<Player>) {
        // Start fresh so finished instances (duel maps) and empty cells are not kept alive.
        buckets.clear()
        // Only vehicle collision queries the index; skip the per-player work when none exist.
        if (VehicleRegistry.all().isEmpty()) return

        for (player in players) {
            val instance = player.instance ?: continue
            if (VehicleRegistry.ride(player) != null) continue

            val box = player.boundingBox
            val start = box.relativeStart()
            val end = box.relativeEnd()
            val minX = player.position.x + start.x()
            val minZ = player.position.z + start.z()
            val maxX = player.position.x + end.x()
            val maxZ = player.position.z + end.z()
            val instanceBuckets = buckets.getOrPut(instance) { HashMap() }

            for (x in cell(minX)..cell(maxX)) {
                for (z in cell(minZ)..cell(maxZ)) {
                    instanceBuckets.getOrPut(cellKey(x, z)) { ArrayList() }.add(player)
                }
            }
        }
    }

    fun forEachCandidate(
        instance: Instance,
        bounds: Bounds,
        action: (Player) -> Unit,
    ) {
        val instanceBuckets = buckets[instance] ?: return
        query += 1
        val currentQuery = query
        for (x in cell(bounds.minX)..cell(bounds.maxX)) {
            for (z in cell(bounds.minZ)..cell(bounds.maxZ)) {
                for (player in instanceBuckets[cellKey(x, z)] ?: continue) {
                    if (candidateQueries.put(player, currentQuery) == currentQuery) continue
                    if (!overlapsY(player, bounds)) continue
                    action(player)
                }
            }
        }
    }

    fun removePlayer(player: Player) {
        candidateQueries.remove(player)
    }

    fun clear() {
        buckets.clear()
        candidateQueries.clear()
        query = 0L
    }

    private fun overlapsY(
        player: Player,
        bounds: Bounds,
    ): Boolean {
        val start = player.boundingBox.relativeStart().y()
        val end = player.boundingBox.relativeEnd().y()
        val minY = player.position.y + start
        val maxY = player.position.y + end
        return minY < bounds.maxY && maxY > bounds.minY
    }

    companion object {
        private const val CELL_SIZE = 16.0

        fun sweptBounds(shapes: List<ShulkerHitbox.Shape>): Bounds? {
            var minX = Double.MAX_VALUE
            var minY = Double.MAX_VALUE
            var minZ = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            var maxY = -Double.MAX_VALUE
            var maxZ = -Double.MAX_VALUE

            for (shape in shapes) {
                for (box in shape.boxes) {
                    minX = min(minX, box.min.x)
                    minY = min(minY, box.min.y)
                    minZ = min(minZ, box.min.z)
                    maxX = max(maxX, box.max.x)
                    maxY = max(maxY, box.max.y)
                    maxZ = max(maxZ, box.max.z)
                }
            }
            if (minX == Double.MAX_VALUE) return null
            return Bounds(minX - 0.05, minY - 0.05, minZ - 0.05, maxX + 0.05, maxY + 0.05, maxZ + 0.05)
        }

        private fun cell(value: Double): Int = floor(value / CELL_SIZE).toInt()

        private fun cellKey(
            x: Int,
            z: Int,
        ): Long = (x.toLong() shl 32) xor (z.toLong() and 0xffffffffL)
    }
}
