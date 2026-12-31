package net.aechronis.queue

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID

/**
 * Tiers written by the game server, one `uuid tier` line per supporter. Reloaded when the file changes; the last
 * good copy stays in use while it is missing or unreadable.
 */
class Tiers(
    private val file: Path,
) {
    private var tiers = emptyMap<UUID, Int>()
    private var loaded: FileTime? = null

    fun reload() {
        if (!Files.exists(file)) return
        val modified = Files.getLastModifiedTime(file)
        if (modified == loaded) return
        tiers =
            Files.readAllLines(file).filter { it.isNotBlank() }.associate { line ->
                val (player, tier) = line.split(' ')
                UUID.fromString(player) to tier.toInt()
            }
        loaded = modified
    }

    fun of(player: UUID): Int = tiers[player] ?: 0
}
