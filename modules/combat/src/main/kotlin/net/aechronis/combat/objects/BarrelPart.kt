package net.aechronis.combat.objects

import net.aechronis.combat.utils.rotatePoint
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.Player
import net.minestom.server.entity.metadata.display.ItemDisplayMeta
import net.minestom.server.item.ItemStack
import kotlin.math.cos
import kotlin.math.sin

/**
 * A model that turns and elevates with a [Cannon]'s barrel and moves on it as the cannon reloads.
 * [pose] gets the share of the reload that is done: 0 right after a shot or without ammunition, 1 when loaded.
 * On a cannon with a [Throw] it first runs from -1 to 0 during each throw, and [pose] also gets the aim: 0 at the lowest
 * elevation, 1 at the highest and while nobody operates it. Other cannons turn the parts themselves and always pass 0.
 */
class BarrelPart(
    val model: String,
    val pose: (reloaded: Double, aim: Double) -> Pose,
) {
    data class Pose(
        /** The model's centre from the barrel's origin, in blocks. */
        val offset: Vec,
        val axis: Vec = Vec(0.0, 1.0, 0.0),
        /** Radians. */
        val angle: Double = 0.0,
        val visible: Boolean = true,
        /** How much longer the model is along its own axes. */
        val stretch: Vec = Vec(1.0),
    )
}

/** A shot that takes [ticks] to throw, with the projectile leaving at [launchTick]. */
data class Throw(
    val ticks: Int,
    val launchTick: Int,
) {
    init {
        require(launchTick in 1..ticks) { "A throw must launch within its own ticks" }
    }
}

/**
 * The spawned parts of one cannon's barrel. With a [viewer] they are only shown to that player, and only while the
 * camera is near [origin], the point on the barrel where the displays are kept: at the eyes, F5 does not show them.
 */
internal class BarrelParts(
    parts: List<BarrelPart>,
    body: Entity,
    position: Pos,
    private val scale: Double,
    private val origin: Vec = Vec.ZERO,
    viewer: Player? = null,
    private val throwTicks: Int = 0,
) {
    private val displays = parts.map { it to VehicleDisplayEntity(body) }
    var reloaded = Double.NaN
        private set
    var aim = Double.NaN
        private set
    private var ticks = 0
    private var thrownFor = throwTicks

    init {
        for ((part, display) in displays) {
            if (viewer != null) {
                display.updateViewableRule { it === viewer }
                (display.entityMeta as ItemDisplayMeta).viewRange = FIRST_PERSON_VIEW_RANGE
            }
            display.spawnWeaponDisplay(requireNotNull(body.instance), at(position), part.model, scale)
        }
    }

    fun follow(position: Pos) = displays.forEach { (_, display) -> display.teleport(at(position)) }

    private fun at(barrel: Pos): Pos = barrel.add(rotatePoint(origin, barrel.yaw, barrel.pitch, 0f))

    fun startThrow() {
        thrownFor = 0
    }

    fun stopThrow() {
        thrownFor = throwTicks
    }

    /** Call every tick. Slow movement is sent in steps, and clients fill in the motion between them. */
    fun update(
        progress: Double,
        aim: Double,
    ) {
        ticks++
        if (thrownFor < throwTicks) {
            thrownFor++
            show(thrownFor.toDouble() / throwTicks - 1, aim, duration = 1)
            return
        }
        if (progress == reloaded) {
            if (aim != this.aim && ticks >= AIM_TICKS) show(progress, aim, AIM_TICKS)
            return
        }
        val released = progress < reloaded
        if (!released && progress < 1.0 && ticks < STEP_TICKS) return
        show(progress, aim, if (released) RELEASE_TICKS else STEP_TICKS)
    }

    private fun show(
        progress: Double,
        aim: Double,
        duration: Int,
    ) {
        ticks = 0
        reloaded = progress
        this.aim = aim
        for ((part, display) in displays) apply(display, part.model, part.pose(progress, aim), duration)
    }

    private fun apply(
        display: VehicleDisplayEntity,
        model: String,
        pose: BarrelPart.Pose,
        duration: Int,
    ) {
        val axis = pose.axis.normalize().mul(sin(pose.angle / 2))
        val meta = display.entityMeta as ItemDisplayMeta
        meta.setNotifyAboutChanges(false)
        try {
            meta.itemStack = if (pose.visible) modelStack(model) else ItemStack.AIR
            meta.translation = pose.offset.sub(origin)
            meta.scale = pose.stretch.mul(scale)
            meta.leftRotation = floatArrayOf(axis.x.toFloat(), axis.y.toFloat(), axis.z.toFloat(), cos(pose.angle / 2).toFloat())
            meta.transformationInterpolationDuration = duration
            meta.transformationInterpolationStartDelta = 0
        } finally {
            meta.setNotifyAboutChanges(true)
        }
    }

    fun remove() = removeWeaponDisplays(*displays.map { it.second }.toTypedArray())

    private companion object {
        const val STEP_TICKS = 4
        const val RELEASE_TICKS = 2
        const val AIM_TICKS = 2

        // In units of 64 blocks: 1.6 blocks, and still under the 4 blocks of F5 at twice the entity distance.
        const val FIRST_PERSON_VIEW_RANGE = 0.025f
    }
}
