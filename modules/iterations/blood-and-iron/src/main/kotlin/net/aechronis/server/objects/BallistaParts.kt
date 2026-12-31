package net.aechronis.server.objects

import net.aechronis.combat.objects.BarrelPart
import net.aechronis.combat.objects.BarrelPart.Pose
import net.minestom.server.coordinate.Vec
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The moving parts of the ballista: the winch draws the arms and string back, then a bolt is picked up, swung over the
 * string, lowered between the rope bundles and pulled back onto the string.
 * Coordinates are in model pixels from the point it aims about, with +Z forward. The left side is at negative X.
 */
object BallistaParts {
    private const val BLOCKS_PER_PIXEL = 0.1

    // How far into the reload each movement ends.
    private const val DRAW_START = 0.06
    private const val DRAW_END = 0.66
    private const val BOLT_TAKEN = 0.71
    private const val BOLT_OVER = 0.86
    private const val BOLT_DOWN = 0.94
    private const val BOLT_SEATED = 0.97

    private const val WINCH_TURNS = 5

    /** From the bolt's middle to the end that the string pushes. */
    private const val BOLT_TAIL = 14.22

    // Where that end is: beside the operator, above the stock, on the stock, and against the drawn string.
    private val tailBeside = Vec(-11.0, -6.0, -21.0)
    private val tailOver = Vec(0.0, 7.6, -7.2)
    private val tailDown = Vec(0.0, 5.867, -7.2)
    private val tailSeated = Vec(0.0, 5.867, -8.44)
    private val pitchBeside = Math.toRadians(85.0)
    private val pitchOver = Math.toRadians(30.0)

    /** How far an arm swings forward when released. */
    private val armSwing = Math.toRadians(28.3)
    private val armPivot = Vec(-4.56, 5.867, 6.422)

    /** Where the string is tied to a drawn left arm, from [armPivot]. */
    private val drawnTip = Vec(-10.86, 0.0, -6.75)
    private const val STRING_LENGTH = 17.46

    private val winch = Vec(0.0, 3.51, -13.159)

    /** Just above the bolt, so the operator looks down the shaft and out between the rope bundles. */
    private val eye = Vec(0.0, 8.85, -22.0)
    val operatorEye: Vec = blocks(eye)

    val all: List<BarrelPart> =
        listOf(
            BarrelPart("aechronis:ballista-arm-left") { reloaded, _ -> Pose(blocks(armPivot), angle = armAngle(reloaded)) },
            BarrelPart("aechronis:ballista-arm-right") { reloaded, _ -> Pose(blocks(mirror(armPivot)), angle = -armAngle(reloaded)) },
            BarrelPart("aechronis:ballista-string") { reloaded, _ -> string(reloaded, left = true) },
            BarrelPart("aechronis:ballista-string") { reloaded, _ -> string(reloaded, left = false) },
            // Whole turns, so that the winch looks still when the arms are released.
            BarrelPart("aechronis:ballista-winch") { reloaded, _ ->
                Pose(blocks(winch), Vec(1.0, 0.0, 0.0), winchAngle(reloaded))
            },
            BarrelPart("aechronis:ballista-bolt") { reloaded, _ ->
                val (tail, pitch) = bolt(reloaded)
                val middle = tail.add(0.0, BOLT_TAIL * sin(pitch), BOLT_TAIL * cos(pitch))
                Pose(blocks(middle), Vec(1.0, 0.0, 0.0), -pitch, visible = reloaded >= BOLT_TAKEN)
            },
        )

    /** The operator grips the winch handles, cranks, and loads the next bolt with the right hand. */
    val operatorArms: List<BarrelPart> =
        listOf(
            BarrelPart("aechronis:crew-arm-right") { reloaded, _ -> arm(reloaded, RIGHT) },
            BarrelPart("aechronis:crew-arm-left") { reloaded, _ -> arm(reloaded, LEFT) },
        )

    private const val RIGHT = -1.0
    private const val LEFT = 1.0

    private fun arm(
        reloaded: Double,
        side: Double,
    ): Pose {
        val palm = palm(reloaded, side)
        // Over the winch when reaching past it.
        val raised = 0.17 * share(palm.z, -11.0, -9.5)
        return armPose(blocks(palm), shoulder(operatorEye, side).add(0.0, raised, 0.0))
    }

    /** Where the hand on [side] is. */
    internal fun palm(
        reloaded: Double,
        side: Double,
    ): Vec {
        val rest = Vec(side * 3.0, 5.6, -12.5)
        val loading = if (side == RIGHT) bolt(reloaded).first.add(side * 1.5, 0.5, -0.3) else rest
        return when {
            reloaded >= 1.0 -> rest
            reloaded < DRAW_START -> between(rest.add(0.0, 0.3, -1.5), handle(reloaded, side), reloaded / DRAW_START)
            reloaded < DRAW_END -> handle(reloaded, side)
            reloaded < BOLT_TAKEN -> between(handle(reloaded, side), loading, share(reloaded, DRAW_END, BOLT_TAKEN))
            else -> between(loading, rest, share(reloaded, BOLT_SEATED, 1.0))
        }
    }

    /** The winch handle on [side], which turns with the winch. */
    private fun handle(
        reloaded: Double,
        side: Double,
    ): Vec {
        val angle = winchAngle(reloaded)
        val y = side * 1.86
        val z = 1.0
        return winch.add(side * 4.8, y * cos(angle) - z * sin(angle), y * sin(angle) + z * cos(angle))
    }

    private fun winchAngle(reloaded: Double): Double = -2 * PI * WINCH_TURNS * drawn(reloaded)

    /** The end of the new bolt that the string pushes, and how far the bolt points up from there. */
    internal fun bolt(reloaded: Double): Pair<Vec, Double> {
        val over = share(reloaded, BOLT_TAKEN, BOLT_OVER)
        val down = share(reloaded, BOLT_OVER, BOLT_DOWN)
        val seated = share(reloaded, BOLT_DOWN, BOLT_SEATED)
        val tail = between(between(between(tailBeside, tailOver, over), tailDown, down), tailSeated, seated)
        return tail to (pitchBeside + (pitchOver - pitchBeside) * smooth(over)) * (1 - smooth(down))
    }

    private fun drawn(reloaded: Double): Double = share(reloaded, DRAW_START, DRAW_END)

    private fun armAngle(reloaded: Double): Double = armSwing * (1 - drawn(reloaded))

    /** The two ends of the left half of the string: at the arm, and at the middle where it pushes the bolt. */
    internal fun stringEnds(reloaded: Double): Pair<Vec, Vec> {
        val angle = armAngle(reloaded)
        val tip =
            armPivot.add(
                drawnTip.x * cos(angle) + drawnTip.z * sin(angle),
                0.0,
                drawnTip.z * cos(angle) - drawnTip.x * sin(angle),
            )
        return tip to Vec(0.0, tip.y, tip.z - sqrt(STRING_LENGTH * STRING_LENGTH - tip.x * tip.x))
    }

    private fun string(
        reloaded: Double,
        left: Boolean,
    ): Pose {
        val (tip, middle) = stringEnds(reloaded)
        val centre = tip.add(middle).div(2.0)
        val angle = atan2(middle.x - tip.x, middle.z - tip.z)
        return if (left) Pose(blocks(centre), angle = angle) else Pose(blocks(mirror(centre)), angle = -angle)
    }

    private fun mirror(point: Vec): Vec = point.withX(-point.x)

    private fun blocks(pixels: Vec): Vec = pixels.mul(BLOCKS_PER_PIXEL)
}
