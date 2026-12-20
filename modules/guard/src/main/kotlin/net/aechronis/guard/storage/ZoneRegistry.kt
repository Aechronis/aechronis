package net.aechronis.guard.storage

import net.aechronis.guard.objects.Zone
import java.util.concurrent.CopyOnWriteArrayList

class ZoneRegistry {
    private val zones = CopyOnWriteArrayList<Zone>()

    // Lookup order, rebuilt on every change so per-move lookups never sort.
    @Volatile
    private var byPriority: List<Zone> = emptyList()

    fun all(): List<Zone> = zones.toList()

    fun get(name: String): Zone? = zones.firstOrNull { it.name.equals(name, ignoreCase = true) }

    @Synchronized
    fun add(zone: Zone) {
        require(zone.name.isNotBlank()) { "Zone name cannot be blank" }
        require(zones.none { it.name.equals(zone.name, ignoreCase = true) }) { "Zone already exists: ${zone.name}" }
        zones += zone
        reindex()
    }

    @Synchronized
    fun replace(zone: Zone) {
        val index = zones.indexOfFirst { it.name.equals(zone.name, ignoreCase = true) }
        require(index >= 0) { "Unknown zone: ${zone.name}" }
        zones[index] = zone
        reindex()
    }

    @Synchronized
    fun remove(name: String): Zone? {
        val zone = get(name) ?: return null
        zones.remove(zone)
        reindex()
        return zone
    }

    fun findAll(
        x: Int,
        y: Int,
        z: Int,
    ): List<Zone> = byPriority.filter { it.bounds.contains(x, y, z) }

    fun find(
        x: Int,
        y: Int,
        z: Int,
    ): Zone? = byPriority.firstOrNull { it.bounds.contains(x, y, z) }

    @Synchronized
    fun replaceAll(values: Collection<Zone>) {
        zones.clear()
        reindex()
        values.forEach(::add)
    }

    private fun reindex() {
        byPriority = zones.sortedWith(compareByDescending<Zone> { it.priority }.thenBy { it.name.lowercase() })
    }
}
