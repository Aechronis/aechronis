package net.aechronis.server.objects

import net.aechronis.combat.objects.BarrelPart.Pose
import net.minestom.server.coordinate.Vec
import kotlin.math.acos
import kotlin.math.max

/** From the middle of a player's arm to the palm, in blocks. */
private const val PALM = 4.5 * 0.9375 / 16

/** From the palm to the other end of the crew-arm model. */
private const val ARM = 20.5 * 0.9375 / 16

/** Arms this close to the eyes look bloated at their real width, most of all on a wide field of view. */
private const val ARM_WIDTH = 0.65

/** Where the arm on [side] leaves the operator's body, below and behind their [eye]. */
internal fun shoulder(
    eye: Vec,
    side: Double,
): Vec = eye.add(side * 0.35, -0.68, -0.25)

/** Lays the crew-arm model from [shoulder] to [palm], both in blocks. */
internal fun armPose(
    palm: Vec,
    shoulder: Vec,
): Pose {
    val arm = palm.sub(shoulder)
    val direction = arm.normalize()
    val stretch = max(1.0, arm.length() / ARM)
    // The model hangs down; turn it the short way round until it points at the palm.
    val down = Vec(0.0, -1.0, 0.0)
    return Pose(
        palm.sub(direction.mul(PALM * stretch)),
        down.cross(direction),
        acos(down.dot(direction)),
        stretch = Vec(ARM_WIDTH, stretch, ARM_WIDTH),
    )
}

/** How far [value] is on the way between two others, from 0 to 1. */
internal fun share(
    value: Double,
    from: Double,
    to: Double,
): Double = ((value - from) / (to - from)).coerceIn(0.0, 1.0)

/** Eases a [share] in and out. */
internal fun smooth(share: Double): Double = share * share * (3 - 2 * share)

internal fun between(
    from: Vec,
    to: Vec,
    share: Double,
): Vec = from.add(to.sub(from).mul(smooth(share)))
