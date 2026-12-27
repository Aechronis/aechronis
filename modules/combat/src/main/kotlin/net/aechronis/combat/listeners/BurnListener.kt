package net.aechronis.combat.listeners

import net.aechronis.combat.Combat
import net.aechronis.combat.utils.CombatDamageKind
import net.aechronis.combat.utils.withCombatAttribution
import net.kyori.adventure.text.Component
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.Damage
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerTickEvent

/** Credits burn damage from Fire Aspect and burning arrows to the player who lit it, so a burn death counts as their kill. */
object BurnListener {
    /** Sets [target] on fire for at least [ticks], as [igniter]'s doing. */
    internal fun ignite(
        target: LivingEntity,
        ticks: Int,
        igniter: Player,
        weapon: Component?,
    ) {
        target.fireTicks = maxOf(target.fireTicks, ticks)
        if (target !is Player) return
        val state = Combat.playerStates.getOrCreate(target)
        state.igniter = igniter
        state.igniterWeapon = weapon
    }

    private fun onDamage(event: EntityDamageEvent) {
        val victim = event.entity as? Player ?: return
        val damage = event.damage
        if (damage.type != DamageType.ON_FIRE || damage.attacker != null) return
        val state = Combat.playerStates[victim] ?: return
        val igniter = state.igniter?.takeIf { it.isOnline } ?: return

        event.isCancelled = true
        Combat.applyDamageWithoutImmunity(
            victim,
            Damage(DamageType.ON_FIRE, igniter, igniter, null, damage.amount)
                .withCombatAttribution(CombatDamageKind.FIRE, state.igniterWeapon),
        )
    }

    private fun clear(player: Player) {
        val state = Combat.playerStates[player] ?: return
        state.igniter = null
        state.igniterWeapon = null
    }

    fun init() {
        Combat.highPriorityEventNode.addListener(EntityDamageEvent::class.java, BurnListener::onDamage)
        // water or time put the fire out: a later, unrelated burn is nobody's kill
        Combat.eventNode.addListener(PlayerTickEvent::class.java) { if (it.player.fireTicks <= 0) clear(it.player) }
        // after the death listeners have read the killing blow
        Combat.lowPriorityEventNode.addListener(PlayerDeathEvent::class.java) { clear(it.player) }
    }
}
