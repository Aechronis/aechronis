package net.aechronis.server.objects

import net.aechronis.combat.objects.BarrelPart
import net.aechronis.combat.objects.BarrelPart.Pose
import net.aechronis.combat.objects.Throw
import net.minestom.server.coordinate.Vec
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * The moving parts of the catapult. The operator aims by holding the beam's long end lower for a higher shot. A throw
 * swings the beam up, and the sling follows, lets go square to the shot, and flips over the tip. To reload, the operator hauls the beam down on a rope until the sling hangs in front of them, lays a stone in it, and
 * hauls again until the beam's tip is in reach, and pushes that down while the sling slides under it.
 * Coordinates are in blocks from the middle of the engine, with +Z forward. The operator's left is at positive X.
 */
object CatapultParts {
    private const val BLOCKS_PER_PIXEL = 2.2631 / 16

    // How far into the reload each movement ends.
    private const val ROPE_GRIPPED = 0.06
    private const val HAULED = 0.46
    private const val STONE_TAKEN = 0.52
    private const val STONE_OVER = 0.62
    private const val STONE_LAID = 0.66
    private const val ROPE_REGRIPPED = 0.70
    private const val IN_REACH = 0.85
    private const val TIP_GRIPPED = 0.88
    private const val PUSHED = 0.97

    /** Pulls on the rope before and after the stone is laid, by the right and the left hand in turn. */
    private const val HEAVES = 8
    private const val LAST_HEAVES = 3
    private const val HEAVE_LENGTH = 0.45

    /** Pushes on the tip, with both hands. */
    private const val PUSHES = 2

    /** Degrees a shot can be aimed up. */
    const val LOWEST = 30f
    const val HIGHEST = 75f

    // Degrees the beam's long end points up from straight back: drawn down for the highest and the lowest shot, with its
    // tip in reach, while the stone is laid, and after a throw.
    private const val READY = -37.0
    private const val READY_LOW = -17.0
    private const val REACHED = -20.0
    private const val LOADING = 4.0
    private const val THROWN = 92.0

    /** Hanging free from the tip, one turn on. */
    private const val SLING_REST = 990.0

    // The ticks of a throw at which the operator lets go of the tip, has both hands up, and lowers them.
    private const val LET_GO = 2.5
    private const val RAISED = 5.0
    private const val LOWERING = 8.0

    /** The stone leaves as the sling comes over the top. */
    val throwing = Throw(ticks = 16, launchTick = 6)

    // How far the beam and the sling are at every tick of a throw: first from where they are drawn to where the stone
    // leaves, then from there to rest. The sling lags, and swings back only once it is above the operator's head.
    private val beamSwing = listOf(0.0, 0.04, 0.16, 0.38, 0.66, 0.88, 1.0)
    private val slingSwing = listOf(0.0, 0.02, 0.09, 0.24, 0.48, 0.76, 1.0)
    private val slingSettling = listOf(0.0, 0.35, 0.7, 0.95, 1.1, 1.08, 1.0, 0.95, 0.98, 1.01, 1.0)

    /** Degrees the beam is past its rest while it runs into its stop and shakes. A low shot adds up to [LOW_OVERRUN]. */
    private val beamShake = listOf(0.0, 7.0, 8.0, 0.0, -7.0, -8.0, -3.0, 2.0, 3.0, 1.0, 0.0)
    private val overrun = listOf(1.0, 1.0, 1.0, 0.8, 0.5, 0.2, 0.0, 0.0, 0.0, 0.0, 0.0)
    private const val HIGH_RELEASE = -10.0
    private const val LOW_OVERRUN = 16.0

    private val launched = throwing.launchTick.toDouble() / throwing.ticks - 1

    private val axle = Vec(0.0, -3.27, 0.0).mul(BLOCKS_PER_PIXEL)
    private const val BEAM = 19.66 * BLOCKS_PER_PIXEL
    private const val BAR = 5.86 * BLOCKS_PER_PIXEL
    private const val SLING = 12.13 * BLOCKS_PER_PIXEL

    /** The pouch does not sink below the trough it slides on. */
    private const val TROUGH = -14.9 * BLOCKS_PER_PIXEL
    private const val TOUCHDOWN = 0.25
    private const val HANDLES = -15.3 * BLOCKS_PER_PIXEL
    private const val ROPE_MODEL = 15.27 * BLOCKS_PER_PIXEL

    // How the models are drawn, in the same degrees.
    private const val BEAM_MODEL = 24.0
    private const val SLING_MODEL = 641.56

    /** Where the operator stands, and their eyes. */
    val station = Vec(0.0, -2.6095, -3.4)
    internal val eye = station.add(0.0, 1.62, 0.0)
    private val ropeHeld = eye.add(0.0, -0.45, 0.55)
    private val ropeLoose = Vec(0.0, -1.5, 0.1)
    private val stonePile = eye.add(-0.65, -1.4, 0.15)

    private const val RIGHT = -1.0
    private const val LEFT = 1.0

    val all: List<BarrelPart> =
        listOf(
            BarrelPart("aechronis:catapult-arm") { reloaded, aim -> turned(axle, beam(reloaded, aim) - BEAM_MODEL) },
            BarrelPart("aechronis:catapult-sling") { reloaded, aim -> turned(tip(reloaded, aim), sling(reloaded, aim) - SLING_MODEL) },
            BarrelPart("aechronis:catapult-pouch") { reloaded, aim -> turned(pouch(reloaded, aim), pouchTilt(reloaded, aim)) },
            BarrelPart("aechronis:catapult-load") { reloaded, aim ->
                turned(stone(reloaded, aim), pouchTilt(reloaded, aim)).copy(visible = reloaded < launched || reloaded >= STONE_TAKEN)
            },
            BarrelPart("aechronis:catapult-ropes") { reloaded, aim ->
                val bar = bar(reloaded, aim)
                Pose(bar, stretch = Vec(1.0, (bar.y - HANDLES) / ROPE_MODEL, 1.0))
            },
            BarrelPart("aechronis:catapult-handles") { reloaded, aim -> Pose(bar(reloaded, aim).withY(HANDLES)) },
            BarrelPart("aechronis:catapult-haul-rope", ::haulRope),
        )

    val operatorArms: List<BarrelPart> =
        listOf(
            BarrelPart("aechronis:crew-arm-right") { reloaded, aim -> arm(reloaded, RIGHT, aim) },
            BarrelPart("aechronis:crew-arm-left") { reloaded, aim -> arm(reloaded, LEFT, aim) },
        )

    /** From the operator's shoulders to between their hands. */
    fun operatorPitch(
        reloaded: Double,
        aim: Double,
    ): Float {
        val hands = palm(reloaded, RIGHT, aim).add(palm(reloaded, LEFT, aim)).div(2.0).sub(eye.add(0.0, -0.25, 0.0))
        return -Math.toDegrees(atan2(hands.y, hands.z)).toFloat()
    }

    private fun arm(
        reloaded: Double,
        side: Double,
        aim: Double,
    ): Pose = armPose(palm(reloaded, side, aim), shoulder(eye, side))

    private fun turned(
        centre: Vec,
        degrees: Double,
    ): Pose = Pose(centre, Vec(1.0, 0.0, 0.0), Math.toRadians(degrees))

    /** A step up from the back by [degrees]. */
    private fun direction(degrees: Double): Vec = Math.toRadians(degrees).let { Vec(0.0, sin(it), -cos(it)) }

    private fun ready(aim: Double): Double = READY_LOW + (READY - READY_LOW) * aim

    /** The beam and the sling during a throw. The sling lets go when it is square to the shot. */
    private fun thrown(
        progress: Double,
        aim: Double,
    ): Pair<Double, Double> {
        val tick = (progress + 1) * throwing.ticks
        val release = THROWN + HIGH_RELEASE + LOW_OVERRUN * (1 - aim)
        val slingRelease = 720 + 90 - (LOWEST + (HIGHEST - LOWEST) * aim)
        if (tick <= throwing.launchTick) {
            val slingReady = slingAt(ready(aim))
            return ready(aim) + (release - ready(aim)) * at(beamSwing, tick) to
                slingReady + (slingRelease - slingReady) * at(slingSwing, tick)
        }
        val since = tick - throwing.launchTick
        return THROWN + at(beamShake, since) + (release - THROWN) * at(overrun, since) to
            slingRelease + (SLING_REST - slingRelease) * at(slingSettling, since)
    }

    /** The value of [steps], one for each tick, at [tick]. */
    private fun at(
        steps: List<Double>,
        tick: Double,
    ): Double {
        val index = min(tick.toInt(), steps.size - 2)
        return steps[index] + (steps[index + 1] - steps[index]) * (tick - index)
    }

    private fun beam(
        reloaded: Double,
        aim: Double,
    ): Double {
        if (reloaded < 0) return thrown(reloaded, aim).first
        val heaves = heaves(reloaded)
        val hauled = min(heaves / HEAVES, 1.0)
        val drawnIn = (heaves - HEAVES).coerceAtLeast(0.0) / LAST_HEAVES
        val pushed = inBursts(share(reloaded, TIP_GRIPPED, PUSHED) * PUSHES) / PUSHES
        return THROWN + (LOADING - THROWN) * hauled + (REACHED - LOADING) * drawnIn + (ready(aim) - REACHED) * pushed
    }

    /** How many pulls on the rope are done. */
    private fun heaves(reloaded: Double): Double =
        inBursts(share(reloaded, ROPE_GRIPPED, HAULED) * HEAVES + share(reloaded, ROPE_REGRIPPED, IN_REACH) * LAST_HEAVES)

    /** Makes every whole step of [count] end with a short rest. */
    private fun inBursts(count: Double): Double = floor(count) + smooth(share(count - floor(count), 0.0, 0.7))

    internal fun tip(
        reloaded: Double,
        aim: Double = 1.0,
    ): Vec = tipAt(beam(reloaded, aim))

    private fun tipAt(beam: Double): Vec = axle.add(direction(beam).mul(BEAM))

    private fun bar(
        reloaded: Double,
        aim: Double,
    ): Vec = axle.sub(direction(beam(reloaded, aim)).mul(BAR))

    private fun sling(
        reloaded: Double,
        aim: Double,
    ): Double = if (reloaded < 0) thrown(reloaded, aim).second else slingAt(beam(reloaded, aim))

    /** The sling hangs from the tip, or lies forward on the trough when the tip is too low for that. */
    private fun slingAt(beam: Double): Double {
        // How far the tip is below a sling that hangs free; it touches down gently, or the pouch would dart forward.
        val low = SLING - (tipAt(beam).y - TROUGH)
        val slack = if (abs(low) < TOUCHDOWN) (low + TOUCHDOWN) * (low + TOUCHDOWN) / (4 * TOUCHDOWN) else low
        return 540 + Math.toDegrees(asin((1 - slack / SLING).coerceIn(0.0, 1.0)))
    }

    internal fun pouch(
        reloaded: Double,
        aim: Double = 1.0,
    ): Vec = tip(reloaded, aim).add(direction(sling(reloaded, aim)).mul(SLING))

    /** The pouch stays level until the sling swings it out. */
    private fun pouchTilt(
        reloaded: Double,
        aim: Double,
    ): Double = (sling(reloaded, aim) - 630).coerceAtLeast(0.0)

    internal fun stone(
        reloaded: Double,
        aim: Double = 1.0,
    ): Vec {
        if (reloaded < 0 || reloaded >= STONE_LAID) return pouch(reloaded, aim)
        val over = pouch(STONE_LAID).add(0.0, 0.3, -0.35)
        return between(
            between(stonePile, over, share(reloaded, STONE_TAKEN, STONE_OVER)),
            pouch(STONE_LAID),
            share(reloaded, STONE_OVER, STONE_LAID),
        )
    }

    /** Where the rope ends that the beam is hauled down with: loose under the tip, then in the operator's hands. */
    private fun ropeEnd(
        reloaded: Double,
        aim: Double,
    ): Vec =
        when {
            reloaded < 0 -> between(tip(reloaded, aim), ropeLoose, share(reloaded, launched, 0.0))
            reloaded < HAULED -> between(ropeLoose, ropeHeld, share(reloaded, 0.0, ROPE_GRIPPED))
            else -> between(ropeHeld, tip(reloaded, aim), share(reloaded, IN_REACH, TIP_GRIPPED))
        }

    private fun haulRope(
        reloaded: Double,
        aim: Double,
    ): Pose {
        val end = ropeEnd(reloaded, aim)
        val rope = tip(reloaded, aim).sub(end)
        val length = rope.length()
        // Too short to see, and without a direction.
        if (length < 0.1) return Pose(end, visible = false)
        val along = Vec(1.0, 0.0, 0.0)
        val direction = rope.div(length)
        return Pose(
            end.add(rope.div(2.0)),
            along.cross(direction),
            acos(along.dot(direction)),
            stretch = Vec(length / ROPE_MODEL, 1.0, 1.0),
        )
    }

    /** Where the hand on [side] is. */
    internal fun palm(
        reloaded: Double,
        side: Double,
        aim: Double = 1.0,
    ): Vec {
        val idle = eye.add(side * 0.35, -0.95, 0.45)
        if (reloaded < 0) {
            // Heave the tip up, let go of it, follow through and drop the hands again.
            val tick = (reloaded + 1) * throwing.ticks
            val heaved = onTip(min(tick, LET_GO) / throwing.ticks - 1, side, aim)
            val raised = eye.add(side * 0.22, 0.3, 0.95)
            return between(between(heaved, raised, share(tick, LET_GO, RAISED)), idle, share(tick, LOWERING, throwing.ticks.toDouble()))
        }
        val onRope = onRope(reloaded, side)
        val held =
            if (side == LEFT || reloaded < HAULED) {
                between(idle, onRope, share(reloaded, 0.0, ROPE_GRIPPED))
            } else {
                val onStone = between(onRope, stone(reloaded).add(-0.1, 0.22, -0.12), share(reloaded, HAULED, STONE_TAKEN))
                between(onStone, onRope, share(reloaded, STONE_LAID, ROPE_REGRIPPED))
            }
        return between(held, onTip(reloaded, side, aim), share(reloaded, IN_REACH, TIP_GRIPPED))
    }

    private fun onTip(
        reloaded: Double,
        side: Double,
        aim: Double,
    ): Vec = tip(reloaded, aim).add(side * 0.13, 0.1, -0.05)

    /** One hand pulls the rope in while the other reaches up along it. */
    private fun onRope(
        reloaded: Double,
        side: Double,
    ): Vec {
        val heaves = heaves(reloaded)
        val done = heaves - floor(heaves)
        val pulling = (heaves.toInt() % 2 == 0) == (side == RIGHT)
        val rope = tip(reloaded).sub(ropeHeld)
        val up = (if (pulling) 1 - done else done) * min(HEAVE_LENGTH, rope.length())
        return ropeHeld.add(rope.normalize().mul(up)).add(side * 0.04, 0.0, 0.0)
    }
}
