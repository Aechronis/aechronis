package net.aechronis.server.weapons

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.objects.Throwable
import net.aechronis.combat.objects.ThrowableImpact
import net.aechronis.combat.objects.ThrowableImpacts
import net.aechronis.combat.utils.CombatDamageKind
import net.aechronis.server.constants.Armor
import net.kyori.adventure.text.Component
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.item.ItemAnimation
import net.minestom.server.potion.Potion

private const val BOW_DRAW_MILLIS = 1_000L
internal const val ARROW_KNOCKBACK = 0.4F
private const val HEAVY_ARCHER_MULTIPLIER = 0.5F
internal const val HEAVY_PROJECTILE_MULTIPLIER = 0.75F

// Handles exactly like a vanilla bow; only the damage is ours, the same at every range and without random crits.
// Not Material.BOW: the client refuses to draw one without vanilla arrows in the inventory.
// Needs a plain arrow in the inventory to draw, and each shot spends one.
internal fun bow(
    name: String,
    label: String,
    damage: Float,
    mountable: Boolean,
    lore: List<Component>,
    mediumMultiplier: Float = 1F,
    heavyMultiplier: Float = 1F,
) = Throwable(
    name = name,
    itemName = title(label),
    itemLore = lore,
    itemModel = model(name),
    throwSpeed = 3.0,
    vanillaArrow = true,
    useAnimation = ItemAnimation.BOW,
    drawMillis = BOW_DRAW_MILLIS,
    mountable = mountable,
    catchesFire = true,
    onImpact = {
        val multiplier =
            when {
                it.target.wears(Armor.medium) -> mediumMultiplier
                it.target.wears(Armor.heavy) -> heavyMultiplier
                else -> 1F
            }
        rangedHit(it, damage * multiplier, knockback = ARROW_KNOCKBACK, heavyShooter = HEAVY_ARCHER_MULTIPLIER)
    },
)

/** Damage scaled by draw strength and the shooter's armor set. */
internal fun rangedHit(
    impact: ThrowableImpact,
    damage: Float,
    knockback: Float = 0F,
    effect: Potion? = null,
    heavyShooter: Float = 0.95F,
    onHurt: (LivingEntity) -> Unit = {},
) {
    val shooterMultiplier =
        when {
            impact.thrower.wears(Armor.light) -> 1.5F
            impact.thrower.wears(Armor.heavy) -> heavyShooter
            else -> 1F
        }
    ThrowableImpacts.damage(damage * impact.power * shooterMultiplier, effect, knockback, onHurt)(impact)
}

/** Arrows and thrown javelins hurt a full heavy set less. Must run after armor has reduced the damage. */
internal fun onProjectileHit(event: EntityDamageEvent) {
    if (Combat.damageKind(event.damage) != CombatDamageKind.PROJECTILE) return
    if ((event.entity as? Player).wears(Armor.heavy)) event.damage.amount *= HEAVY_PROJECTILE_MULTIPLIER
}

/** Whether every piece of [set] is worn. */
private fun LivingEntity?.wears(set: List<ArmorPiece>): Boolean = this is Player && ArmorPiece.getWorn(this).containsAll(set)
