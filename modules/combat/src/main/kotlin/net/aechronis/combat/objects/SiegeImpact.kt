package net.aechronis.combat.objects

import net.aechronis.combat.Combat
import net.aechronis.combat.utils.CombatDamageKind
import net.aechronis.combat.utils.Particles
import net.aechronis.combat.utils.withCombatAttribution
import net.kyori.adventure.text.Component
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Player
import net.minestom.server.entity.damage.Damage
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.instance.Instance
import kotlin.math.abs

/** How a siege engine's shot lands: a separate direct hit, and a blast that breaks a fixed shape. */
class SiegeImpact(
    /** Damage to whoever the shot itself hits. Shields do not stop it. */
    val directDamage: Float,
    /** Damage to a vehicle. In a blast it falls off with distance like the player damage does. */
    val vehicleDamage: Float,
    /** Blocks to break, relative to the block that was hit. */
    val blockOffsets: List<BlockVec> = emptyList(),
) {
    /** Resolves a hit made while flying along [direction]. Without an [explosionRadius] only what was hit is hurt. */
    internal fun land(
        impact: ProjectileImpact,
        instance: Instance,
        direction: Vec,
        explosionRadius: Int,
        explosionDamage: Float,
        source: Player?,
        weapon: Component?,
        ammoType: AmmoTypes?,
    ) {
        val pos = impact.point.asPos()
        impact.entity?.let { target ->
            Particles.bloodParticle(instance, pos)
            // Attributed as an explosion: no shield stops it, and zones that forbid explosions stay safe.
            val damage =
                Damage(DamageType.PLAYER_EXPLOSION, source, source, pos, directDamage)
                    .withCombatAttribution(CombatDamageKind.EXPLOSION, weapon)
            Combat.applyDamageWithoutImmunity(target, damage)
        }
        if (explosionRadius > 0) {
            Explosion.siege(
                instance = instance,
                pos = pos,
                radius = explosionRadius,
                damage = explosionDamage,
                source = source,
                weapon = weapon,
                ammoType = ammoType,
                vehicleDamage = vehicleDamage,
                blocks = blocksAt(pos, direction, blockOffsets),
            )
            return
        }
        val hull = impact.vehicle
        if (hull != null) {
            VehicleRegistry.runtime(hull)?.vehicle?.takeDamage(hull, ammoType, vehicleDamage, source, weapon)
        }
        Particles.dustParticle(instance, pos)
    }

    companion object {
        /** A 3x3x3 cube. */
        val CUBE: List<BlockVec> =
            (-1..1).flatMap { x -> (-1..1).flatMap { y -> (-1..1).map { z -> BlockVec(x, y, z) } } }

        /** The [offsets] around the block hit at [point] on its face, coming along [direction]. */
        internal fun blocksAt(
            point: Point,
            direction: Vec,
            offsets: List<BlockVec>,
        ): Set<BlockVec> {
            val center = point.add(direction.normalize().mul(0.01)).asBlockVec()
            return offsets.mapTo(LinkedHashSet()) { center.add(it) }
        }

        /** A 3x3 without its corners, one block deep, facing along [direction]. */
        internal fun plus(direction: Vec): List<BlockVec> {
            val side = if (abs(direction.x) > abs(direction.z)) BlockVec(0, 0, 1) else BlockVec(1, 0, 0)
            return listOf(
                BlockVec(0, 0, 0),
                BlockVec(0, 1, 0),
                BlockVec(0, -1, 0),
                side,
                BlockVec(-side.blockX(), 0, -side.blockZ()),
            )
        }
    }
}
