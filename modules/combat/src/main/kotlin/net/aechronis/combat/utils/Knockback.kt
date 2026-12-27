package net.aechronis.combat.utils

import net.aechronis.combat.Combat
import net.aechronis.combat.listeners.FallDistanceListener
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.network.packet.server.play.EntityVelocityPacket
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/** Vanilla knockback. Use this instead of Minestom's takeKnockback, which pulls airborne and swimming players down. */
internal object Knockback {
    private const val TICKS_PER_SECOND = 20.0
    private const val MAX_LIFT = 0.4

    /** Applies the impulses [push] adds to the target's current velocity as one velocity update. */
    fun apply(
        target: LivingEntity,
        push: (Vec) -> Vec,
    ) {
        val current = currentVelocity(target)
        val velocity = push(current)
        if (velocity == current) return
        if (target is Player) {
            // vanilla sends the knockback to the victim only and keeps the server's pre-hit velocity,
            // so leftover knockback never stacks into the next hit of a combo
            target.sendPacket(EntityVelocityPacket(target.entityId, velocity.div(TICKS_PER_SECOND)))
        } else {
            target.velocity = velocity
        }
    }

    /** Vanilla's impulse of [power] blocks per tick, away from the direction ([xd], [zd]). */
    fun push(
        target: LivingEntity,
        velocity: Vec,
        power: Double,
        xd: Double,
        zd: Double,
    ): Vec {
        val resistance =
            target.getAttribute(Attribute.KNOCKBACK_RESISTANCE)?.value?.coerceIn(0.0, 1.0) ?: 0.0
        val impulse = power * (1.0 - resistance) * TICKS_PER_SECOND
        if (impulse <= 0.0) return velocity

        var dirX = xd
        var dirZ = zd
        while (dirX * dirX + dirZ * dirZ < 1.0e-5) {
            dirX = (Random.nextDouble() - Random.nextDouble()) * 0.01
            dirZ = (Random.nextDouble() - Random.nextDouble()) * 0.01
        }
        val length = sqrt(dirX * dirX + dirZ * dirZ)

        return Vec(
            velocity.x / 2.0 - dirX / length * impulse,
            if (target.isOnGround) min(MAX_LIFT * TICKS_PER_SECOND, velocity.y / 2.0 + impulse) else velocity.y,
            velocity.z / 2.0 - dirZ / length * impulse,
        )
    }

    /**
     * Minestom only adds gravity to a player's velocity, ignoring water and the player's own jumps, so its vertical part
     * can be far below the real one. Players move themselves, so theirs comes from the last movement they reported.
     */
    private fun currentVelocity(target: LivingEntity): Vec {
        if (target !is Player) return target.velocity
        val moved = if (target.isOnGround) 0.0 else Combat.playerStates[target]?.lastMoveY(target) ?: 0.0
        val inWater = FallDistanceListener.isInWater(target)
        val aerodynamics = target.aerodynamics
        val perTick = if (inWater) moved else (moved - aerodynamics.gravity()) * aerodynamics.verticalAirResistance()
        return target.velocity.withY(perTick * TICKS_PER_SECOND)
    }
}
