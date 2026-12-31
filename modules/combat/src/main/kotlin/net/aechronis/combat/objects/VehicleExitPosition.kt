package net.aechronis.combat.objects

import net.aechronis.combat.utils.Ray
import net.aechronis.combat.utils.rotatePoint
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/** Whether no block is between the eyes of [player] when standing at [from] and at [to]. */
internal fun isClearPath(
    instance: Instance,
    player: Player,
    from: Pos,
    to: Pos,
): Boolean = Ray(from.add(0.0, player.eyeHeight, 0.0), to.sub(from).asVec()).firstBlock(instance) == null

/** Physical dismount placement, independent of crew-session teardown. */
internal object VehicleExitPosition {
    /** Rounding can put feet that rest on a surface just below it, which counts as inside the block. */
    private const val FOOT_CLEARANCE = 0.001

    /** Prefer a nearby physical deck surface before the hull-wide fallback. */
    fun move(
        player: Player,
        vehicle: Vehicle,
        entity: Entity,
        definition: VehicleSeat,
        stationPosition: () -> Pos,
    ) {
        val instance = entity.instance ?: return
        val station = stationPosition().add(0.0, FOOT_CLEARANCE, 0.0)
        definition.exitOffset?.let { offset ->
            // A wall can block the seat's own side, so try where the rest of the crew gets off too.
            val others = vehicle.seats.mapNotNull { it.exitOffset }.sortedBy { it.distanceSquared(offset) }
            for (exit in listOf(offset) + others) {
                val position =
                    entity.position
                        .add(rotatePoint(exit, entity.position.yaw, entity.position.pitch, vehicle.hitboxRoll(entity)))
                        .add(0.0, FOOT_CLEARANCE, 0.0)
                if (isSafeExitPosition(player, position, instance) && isClearPath(instance, player, station, position)) {
                    player.teleport(position.withView(player.position.yaw, player.position.pitch))
                    return
                }
            }
        }
        // Standing crew step off where their stand-in figure was shown.
        if (definition.standing && isSafeExitPosition(player, station, instance)) {
            player.teleport(station.withView(player.position.yaw, player.position.pitch))
            return
        }
        val clearance = max(player.boundingBox.width(), player.boundingBox.depth()) / 2 + 0.05
        val candidates =
            vehicle.collisionHitbox
                .at(entity.position, vehicle.hitboxRoll(entity))
                .boxes
                .map { box ->
                    val centerX = (box.min.x + box.max.x) / 2
                    val centerZ = (box.min.z + box.max.z) / 2
                    // A narrow platform collapses to one shared midpoint; deriving
                    // both ends separately can invert the range through rounding.
                    val xRadius = ((box.max.x - box.min.x) / 2 - clearance).coerceAtLeast(0.0)
                    val zRadius = ((box.max.z - box.min.z) / 2 - clearance).coerceAtLeast(0.0)
                    Pos(
                        station.x.coerceIn(centerX - xRadius, centerX + xRadius),
                        box.max.y + FOOT_CLEARANCE,
                        station.z.coerceIn(centerZ - zRadius, centerZ + zRadius),
                        player.position.yaw,
                        player.position.pitch,
                    )
                }.filter { candidate ->
                    val dx = candidate.x - station.x
                    val dz = candidate.z - station.z
                    dx * dx + dz * dz <= 64.0 && abs(candidate.y - station.y) <= 6.0
                }.sortedBy { it.distanceSquared(station) }
        val safe =
            candidates.firstOrNull { candidate ->
                isSafeExitPosition(player, candidate, instance) &&
                    isClearPath(instance, player, station, candidate) &&
                    vehicle.hitbox.resolveCollision(
                        entity.position,
                        entity.position.yaw,
                        entity.position.pitch,
                        vehicle.hitboxRoll(entity),
                        candidate,
                        player.boundingBox.relativeStart(),
                        player.boundingBox.relativeEnd(),
                    ) == null
            }
        if (safe != null) player.teleport(safe) else moveToSafeExit(player, vehicle, entity, station)
    }

    private fun moveToSafeExit(
        player: Player,
        vehicle: Vehicle,
        source: Entity,
        station: Pos,
    ) {
        val instance = source.instance ?: return
        val sourcePosition = source.position
        val box = player.boundingBox
        val clearance = max(box.width(), box.depth()) + 0.35
        val baseRadius = max(vehicle.hitbox.getMaxDistanceFrom(Vec.ZERO), vehicle.collisionHitbox.radius) + clearance
        val yOffsets = listOf(0.0, 1.0, -1.0, 2.0)
        val candidates =
            buildList {
                for (radius in listOf(baseRadius, baseRadius + 1.0, baseRadius + 2.0)) {
                    for (step in 0 until 8) {
                        val angle = Math.PI * 2.0 * step / 8.0
                        for (yOffset in yOffsets) {
                            add(
                                Pos(
                                    sourcePosition.x + sin(angle) * radius,
                                    player.position.y + yOffset,
                                    sourcePosition.z + cos(angle) * radius,
                                    player.position.yaw,
                                    player.position.pitch,
                                ),
                            )
                        }
                    }
                }
            }
        // These are far enough out to lie behind a wall, which nobody may get past by dismounting.
        val safe =
            candidates.firstOrNull { candidate ->
                isSafeExitPosition(player, candidate, instance) && isClearPath(instance, player, station, candidate)
            }
        if (safe != null) {
            player.teleport(safe)
            return
        }

        vehicle.collisionHitbox
            .at(sourcePosition, vehicle.hitboxRoll(source))
            .resolveCollision(
                player.position,
                box.relativeStart(),
                box.relativeEnd(),
            )?.position
            ?.takeIf { isClearPath(instance, player, station, it) }
            ?.let(player::teleport)
    }

    private fun isSafeExitPosition(
        player: Player,
        position: Pos,
        instance: Instance,
    ): Boolean {
        val box = player.boundingBox
        val start = box.relativeStart()
        val end = box.relativeEnd()
        for (x in floor(position.x + start.x).toInt()..floor(position.x + end.x).toInt()) {
            for (y in floor(position.y + start.y).toInt()..floor(position.y + end.y).toInt()) {
                for (z in floor(position.z + start.z).toInt()..floor(position.z + end.z).toInt()) {
                    if (instance.getBlock(x, y, z).solid()) return false
                }
            }
        }
        return VehicleRegistry.all().none { runtime ->
            val entity = runtime.entity
            val vehicle = runtime.vehicle
            entity.instance === instance &&
                vehicle.collisionHitbox
                    .at(entity.position, vehicle.hitboxRoll(entity))
                    .resolveCollision(position, start, end) != null
        }
    }
}
