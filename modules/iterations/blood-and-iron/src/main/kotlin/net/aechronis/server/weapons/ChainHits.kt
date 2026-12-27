package net.aechronis.server.weapons

import net.aechronis.combat.objects.Item
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.potion.Potion
import net.minestom.server.potion.PotionEffect
import java.util.WeakHashMap

/** Longest gap between two hits of a chain. Must exceed the slowest chaining cooldown (0.78 s). */
private const val CHAIN_WINDOW_MILLIS = 3_000L
private const val CHAIN_HITS = 3
private const val CHAIN_SPEED_TICKS = 100

private class Chain(
    val weapon: Item,
    val hits: Int,
    val lastHit: Long,
)

private val chains = WeakHashMap<Player, Chain>()

/** Every third chained main hand hit with a chaining sword gives Speed I. */
internal fun countChainHit(event: EntityDamageEvent) {
    if (event.damage.type != DamageType.PLAYER_ATTACK) return
    val attacker = event.damage.attacker as? Player ?: return
    val weapon = Item.getFromItemStack(attacker.itemInMainHand) ?: return
    if (weapon != bastardSword && weapon != swordbreaker) return

    val now = System.currentTimeMillis()
    val previous = chains[attacker]?.takeIf { it.weapon == weapon && now - it.lastHit <= CHAIN_WINDOW_MILLIS }
    val hits = (previous?.hits ?: 0) + 1
    if (hits < CHAIN_HITS) {
        chains[attacker] = Chain(weapon, hits, now)
        return
    }
    chains.remove(attacker)
    attacker.addEffect(Potion(PotionEffect.SPEED, 0, CHAIN_SPEED_TICKS, Potion.ICON_FLAG))
}
