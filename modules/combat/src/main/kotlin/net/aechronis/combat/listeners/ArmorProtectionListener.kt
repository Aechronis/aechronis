package net.aechronis.combat.listeners

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.utils.Enchants
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent

object ArmorProtectionListener {
    // Vanilla's minecraft:bypasses_armor damage types.
    private val bypassesArmor =
        setOf(
            DamageType.CRAMMING,
            DamageType.DRAGON_BREATH,
            DamageType.DROWN,
            DamageType.ENDER_PEARL,
            DamageType.FALL,
            DamageType.FLY_INTO_WALL,
            DamageType.FREEZE,
            DamageType.GENERIC,
            DamageType.GENERIC_KILL,
            DamageType.IN_WALL,
            DamageType.INDIRECT_MAGIC,
            DamageType.MAGIC,
            DamageType.ON_FIRE,
            DamageType.OUTSIDE_BORDER,
            DamageType.SONIC_BOOM,
            DamageType.STALAGMITE,
            DamageType.STARVE,
            DamageType.WITHER,
        )

    fun onEntityDamage(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        if (event.damage.type == DamageType.OUT_OF_WORLD) return
        event.damage.amount = ArmorPiece.reduceDamage(player, event.damage.amount, event.damage.type in bypassesArmor)
    }

    private fun applyEnchants(event: EntityDamageEvent) {
        val player = event.entity as? Player ?: return
        event.damage.amount *= Enchants.protectionFactor(player, event.damage)
    }

    fun init() {
        Combat.highPriorityEventNode.addListener(EntityDamageEvent::class.java, ArmorProtectionListener::onEntityDamage)
        // after armor, like vanilla
        Combat.highPriorityEventNode.addListener(EntityDamageEvent::class.java, ArmorProtectionListener::applyEnchants)
    }
}
