package net.aechronis.combat

import net.minestom.server.instance.block.Block

data class CombatConfig(
    val combatDurationSeconds: Long = 30L,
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
    val enchants: EnchantConfig = EnchantConfig(),
)

/** Enchantment strength per level. Defaults are vanilla; an iteration overrides what it needs. */
data class EnchantConfig(
    /** Sharpness adds `sharpnessPerLevel * level + sharpnessBase` damage. */
    val sharpnessPerLevel: Double = 0.5,
    val sharpnessBase: Double = 0.5,
    /** Share of the weapon's own damage each level of Sharpness adds, on top of the flat damage. */
    val sharpnessSharePerLevel: Double = 0.0,
    /** Power adds `powerPerLevel * level + powerBase` of the arrow's damage. */
    val powerPerLevel: Double = 0.25,
    val powerBase: Double = 0.25,
    val knockbackPerLevel: Double = 0.5,
    val fireAspectTicksPerLevel: Int = 80,
    /** Each protection point removes `protectionPerPoint` of the damage, up to `protectionMaxPoints`. Fall damage keeps vanilla values. */
    val protectionPointsPerLevel: Int = 1,
    /** Points per level of Fire, Blast and Projectile Protection against their own damage. */
    val specialProtectionPointsPerLevel: Int = 2,
    val protectionMaxPoints: Int = 20,
    val protectionPerPoint: Double = 0.04,
    val fireProtectionBurnReductionPerLevel: Double = 0.15,
    val thornsChancePerLevel: Double = 0.15,
    val thornsMinDamage: Float = 1f,
    val thornsMaxDamage: Float = 4f,
)
