package net.aechronis.combat

import net.minestom.server.instance.block.Block

data class CombatConfig(
    val combatDurationSeconds: Long = 10L,
    val corpseDespawnSeconds: Int = 300,
    /** How long a dead player watches their body before respawning; 0 respawns them at once. */
    val deathCamSeconds: Int = 10,
    /** Blocks that explosions must leave intact. */
    val noBlockExplodeList: List<Block> =
        listOf(
            Block.BARREL,
            Block.BEDROCK,
            Block.OBSIDIAN,
        ),
)
