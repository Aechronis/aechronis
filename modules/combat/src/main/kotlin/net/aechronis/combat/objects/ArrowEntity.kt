package net.aechronis.combat.objects

import net.minestom.server.ServerFlag
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.metadata.projectile.ArrowMeta

/**
 * A vanilla arrow moved by its [Projectile]. The client simulates the flight itself from the spawn velocity,
 * so only Minestom's periodic synchronization is sent while it flies.
 */
internal class ArrowEntity(
    shooter: Entity?,
    critical: Boolean,
    launch: Vec,
) : Entity(EntityType.ARROW) {
    private val meta = entityMeta as ArrowMeta

    init {
        meta.shooter = shooter
        meta.isCritical = critical
        velocity = launch.mul(TICKS_PER_SECOND)
    }

    // The projectile owns the movement.
    override fun movementTick() = Unit

    fun moveTo(
        pos: Pos,
        movement: Vec,
    ) {
        velocity = movement.mul(TICKS_PER_SECOND)
        refreshPosition(arrowView(pos, movement), false, false)
    }

    /** Leaves the arrow stuck where it hit a block, pulled back a little like vanilla's. */
    fun stick(
        pos: Pos,
        movement: Vec,
    ) {
        velocity = Vec.ZERO
        meta.isCritical = false
        meta.isInGround = true
        refreshPosition(arrowView(pos.sub(movement.normalize().mul(0.05)), movement), false, false)
        synchronizePosition()
        sendPacketToViewers(velocityPacket)
    }

    companion object {
        private val TICKS_PER_SECOND = ServerFlag.SERVER_TICKS_PER_SECOND.toDouble()

        /** Arrows use the opposite yaw and pitch signs of every other entity. */
        fun arrowView(
            pos: Pos,
            movement: Vec,
        ): Pos = pos.withDirection(movement).let { it.withView(-it.yaw, -it.pitch) }
    }
}
