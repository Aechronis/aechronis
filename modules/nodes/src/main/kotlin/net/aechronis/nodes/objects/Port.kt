package net.aechronis.nodes.objects

import net.aechronis.nodes.Message
import net.aechronis.nodes.Nodes
import net.aechronis.nodes.utils.ChatColor
import net.kyori.adventure.text.Component
import net.minestom.server.command.CommandSender
import net.minestom.server.item.Material

// tier -> max warp distance in blocks (used for colonization reach)
val PORT_TIER_WARP_DIST: Map<Int, Int> = mapOf(
    1 to 2500,
    2 to 5000,
    3 to 10000,
)

// 12 ms per block: 2500 blocks = 30s, 5000 blocks = 60s, 10000 blocks = 120s
internal fun portWarpTimeMs(distanceBlocks: Double, tier: Int): Long {
    val baseMs = distanceBlocks * 12.0
    val divisor = when (tier) {
        2 -> 1.5
        3 -> 3.0
        else -> 1.0
    }
    return (baseMs / divisor).toLong().coerceAtLeast(1L)
}

// tier -> fish produced per income period
private val PORT_TIER_INCOME: Map<Int, Map<Material, Double>> = mapOf(
    1 to mapOf(Material.COD to 1.0),
    2 to mapOf(Material.COD to 2.0, Material.SALMON to 1.0),
    3 to mapOf(Material.COD to 3.0, Material.SALMON to 2.0, Material.TROPICAL_FISH to 1.0),
)

class Port(
    val name: String,
    chunkX: Int,
    chunkZ: Int,
    tier: Int,
    val isPublic: Boolean,
) : Building(chunkX, chunkZ, tier, Component.text("Port: $name")) {
    companion object {

        fun load(name: String, chunkX: Int, chunkZ: Int, tier: Int, isPublic: Boolean): Port = Port(name, chunkX, chunkZ, tier, isPublic).also { Building.register(it) }

        fun getByName(name: String): Port? = Building.all().asSequence().filterIsInstance<Port>().firstOrNull { it.name == name }

        fun create(name: String, chunkX: Int, chunkZ: Int, tier: Int, isPublic: Boolean): Result<Port> {
            if (Building.all().asSequence().filterIsInstance<Port>().any { it.name == name }) return Result.failure(net.aechronis.nodes.constants.ErrorPortExists)
            if (Building.hasAt(chunkX, chunkZ)) return Result.failure(net.aechronis.nodes.constants.ErrorChunkHasBuilding)
            return Port(name, chunkX, chunkZ, tier, isPublic).also {
                Building.register(it)
                Nodes.markWorldDirty()
            }.let { Result.success(it) }
        }

        fun getOwner(port: Port): Town? {
            if (port.isPublic) return null
            val chunk = TerritoryChunk.fromCoord(Coord(port.chunkX, port.chunkZ)) ?: return null
            return chunk.occupier ?: chunk.territory.occupier ?: chunk.territory.town
        }
    }

    override val type: String = "port"
    override val minimapIconCodepoint: Int = 0xE001

    val maxWarpDistance: Int
        get() = PORT_TIER_WARP_DIST.getValue(tier)

    override fun income(): Map<Material, Double> = PORT_TIER_INCOME.getValue(tier)

    override fun createSaveState(): PortSaveState = PortSaveState(this)

    class PortSaveState(p: Port) : BuildingSaveState() {
        override val type = p.type
        val name = p.name
        override val chunkX = p.chunkX
        override val chunkZ = p.chunkZ
        override val tier = p.tier
        val isPublic = p.isPublic
    }

    override fun printInfo(sender: CommandSender) {
        Message.print(sender, "${ChatColor.AQUA}${ChatColor.BOLD}Port ${this.name}:")
        Message.print(sender, "${ChatColor.AQUA}- Chunk: (${this.chunkX}, ${this.chunkZ})")
        Message.print(sender, "${ChatColor.AQUA}- Tier: ${this.tier} ${ChatColor.GRAY}(colonization reach $maxWarpDistance blocks)")

        if (this.isPublic) {
            Message.print(sender, "${ChatColor.AQUA}- Public")
        } else {
            val owner = getOwner(this)
            val ownerName = if (owner !== null) {
                owner.name
            } else {
                "${ChatColor.GRAY}None"
            }
            Message.print(sender, "${ChatColor.AQUA}- Owner: $ownerName")
            Message.print(sender, "${ChatColor.AQUA}- Access: Allies only")
        }
    }
}
