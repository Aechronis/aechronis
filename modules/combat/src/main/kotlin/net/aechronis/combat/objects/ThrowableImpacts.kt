package net.aechronis.combat.objects

import net.aechronis.combat.Combat
import net.aechronis.combat.listeners.BurnListener
import net.aechronis.combat.utils.CombatDamageKind
import net.aechronis.combat.utils.Knockback
import net.aechronis.combat.utils.MeleeHit
import net.aechronis.combat.utils.Particles
import net.aechronis.combat.utils.withCombatAttribution
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.Damage
import net.minestom.server.instance.Instance
import net.minestom.server.potion.Potion

/** A thrown item landing on a block, or on [target] when it hit an entity. */
class ThrowableImpact(
    val throwable: Throwable,
    val thrower: LivingEntity,
    val instance: Instance,
    val target: LivingEntity?,
    val point: Point,
    /** The way it was thrown, of any length. */
    val direction: Vec,
    /** The only entities an AI-thrown item may affect; null when thrown by a player. */
    val validTargets: Set<Entity>? = null,
    /** Draw strength of a bow shot, 1 for everything else. */
    val power: Float = 1F,
    /** Whether it was alight when it landed. */
    val burning: Boolean = false,
    /** From the Power enchantment of the bow that shot it. */
    internal val powerMultiplier: Float = 1F,
    /** The body of the vehicle it hit instead of an entity. */
    internal val vehicle: Entity? = null,
)

/** How long vanilla's burning arrows set their target on fire. */
private const val BURNING_HIT_FIRE_TICKS = 100

object ThrowableImpacts {
    fun explosion(
        radius: Int,
        damage: Float,
        fire: Double = 0.0,
        ammoType: AmmoTypes? = AmmoTypes.EXPLOSIVE,
        maxBlocks: Int = Int.MAX_VALUE,
    ): (ThrowableImpact) -> Unit {
        require(maxBlocks >= 0) { "Explosion maxBlocks must be non-negative" }
        require(radius >= 0) { "Explosion radius must be non-negative" }
        require(damage >= 0f) { "Explosion damage must be non-negative" }
        require(fire.isFinite() && fire in 0.0..1.0) { "Explosion fire must be between 0 and 1" }
        return { impact ->
            val validTargets = impact.validTargets
            if (validTargets == null) {
                Explosion(
                    instance = impact.instance,
                    pos = impact.point.asPos(),
                    radius = radius,
                    fire = fire,
                    damage = damage,
                    source = impact.thrower as? Player,
                    weapon = impact.throwable.itemName,
                    ammoType = ammoType,
                    maxBlocks = maxBlocks,
                )
            } else {
                Explosion.againstTargets(
                    instance = impact.instance,
                    pos = impact.point.asPos(),
                    radius = radius,
                    damage = damage,
                    attacker = impact.thrower,
                    validTargets = validTargets,
                    weapon = impact.throwable.itemName,
                    ammoType = ammoType,
                )
            }
        }
    }

    /** Also gives a target that survived the damage [effect], knocks it back the way the item flew and then runs [onHurt]. */
    fun damage(
        damage: Float,
        effect: Potion? = null,
        knockback: Float = 0f,
        onHurt: (LivingEntity) -> Unit = {},
    ): (ThrowableImpact) -> Unit {
        require(damage >= 0f) { "Impact damage must be non-negative" }
        return { impact -> applyDamage(impact, damage, effect, knockback, onHurt) }
    }

    private fun applyDamage(
        impact: ThrowableImpact,
        damage: Float,
        effect: Potion?,
        knockback: Float,
        onHurt: (LivingEntity) -> Unit,
    ) {
        val pos = impact.point.asPos()
        val target = impact.target
        if (target == null) {
            Particles.dustParticle(impact.instance, pos)
            val hull = impact.vehicle ?: return
            VehicleRegistry.runtime(hull)?.vehicle?.takeDamage(
                hull,
                AmmoTypes.ARROW,
                damage * impact.powerMultiplier,
                impact.thrower as? Player,
                impact.throwable.itemName,
            )
            return
        }
        Particles.bloodParticle(impact.instance, pos)
        val hit =
            Damage
                .fromProjectile(impact.thrower, null, damage * impact.powerMultiplier)
                .withCombatAttribution(CombatDamageKind.PROJECTILE, impact.throwable.itemName)
        // Vanilla arrows and tridents respect damage immunity: inside it only a harder hit counts, without knockback.
        val result =
            when {
                impact.throwable.vanillaFlight -> Combat.applyMeleeDamage(target, hit)
                Combat.applyDamageWithoutImmunity(target, hit) -> MeleeHit.FULL
                else -> MeleeHit.NONE
            }
        val damaged = result != MeleeHit.NONE
        if (damaged && impact.burning && !target.isDead) {
            val thrower = impact.thrower
            if (thrower is Player) {
                BurnListener.ignite(target, BURNING_HIT_FIRE_TICKS, thrower, impact.throwable.itemName)
            } else {
                target.fireTicks = maxOf(target.fireTicks, BURNING_HIT_FIRE_TICKS)
            }
        }
        if (damaged && effect != null && !target.isDead) target.addEffect(effect)
        if (result == MeleeHit.FULL && knockback > 0f) {
            Knockback.apply(target) {
                Knockback.push(target, it, knockback.toDouble(), -impact.direction.x(), -impact.direction.z())
            }
        }
        if (damaged && !target.isDead) onHurt(target)
        (impact.thrower as? Player)?.playSound(Sound.sound(Key.key("entity.experience_orb.pickup"), Sound.Source.PLAYER, 1.0f, 1.0f))
    }
}
