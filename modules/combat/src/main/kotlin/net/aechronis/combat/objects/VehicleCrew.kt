package net.aechronis.combat.objects

import net.aechronis.combat.Combat
import net.aechronis.combat.utils.LagCompensation
import net.aechronis.combat.utils.VehicleCameraDistance
import net.aechronis.utils.VisibilityRules
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Pos
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.Player
import net.minestom.server.entity.metadata.display.ItemDisplayMeta
import net.minestom.server.item.ItemStack
import net.minestom.server.utils.entity.EntityUtils
import kotlin.Throwable

/** Owns crew transitions and their temporary player state; occupancy stays in [VehicleRegistry]. */
internal class VehicleCrew(
    private val vehicle: Vehicle,
    private val seatWorldPosition: (Entity, Int) -> Pos,
    private val gunnerSeatWorldPosition: (Entity, Int) -> Pos,
) {
    fun board(
        player: Player,
        entity: Entity,
    ): Boolean {
        reconcileOccupant(player)
        VehicleRegistry.ridesOf(entity).forEach { reconcileOccupant(it.player) }
        if (!canEnter(player, entity)) return false
        val free = vehicle.seats.filter { VehicleRegistry.occupant(entity, it.id) == null }
        if (free.isEmpty()) {
            player.sendMessage(
                Component.text("All crew seats are occupied. You can still ride by standing on the vehicle.", NamedTextColor.RED),
            )
            return false
        }
        val definition = free.firstOrNull { vehicle.canReach(player, entity, it) }
        if (definition == null) {
            player.sendMessage(Component.text("Something is in the way.", NamedTextColor.RED))
            return false
        }
        try {
            enterSeat(player, entity, definition)
        } catch (failure: Throwable) {
            Cleanup(failure).attempt { forceExit(player) }
            throw failure
        }
        return VehicleRegistry.ride(player)?.entity === entity
    }

    private fun enterSeat(
        player: Player,
        entity: Entity,
        definition: VehicleSeat,
    ) {
        if (definition.role.drives) {
            vehicle.onEnter(player, entity)
        } else {
            vehicle.onGunnerEnter(player, entity, vehicle.gunnerSeats.indexOf(definition))
        }
    }

    /** An occupied target never releases the old seat; transfers retain the original hotbar session. */
    fun switchSeat(
        player: Player,
        index: Int,
    ): Boolean {
        val original = VehicleRegistry.ride(player)?.takeIf { it.vehicle === vehicle } ?: return false
        val destination = vehicle.seats.getOrNull(index) ?: return false
        if (original.definition == destination) return true
        VehicleRegistry.occupant(original.entity, destination.id)?.let { reconcileOccupant(it.player) }
        if (VehicleRegistry.occupant(original.entity, destination.id) != null) {
            player.sendMessage(Component.text("${destination.name} is occupied.", NamedTextColor.RED))
            return false
        }
        if (!vehicle.canReach(player, original.entity, destination)) {
            player.sendMessage(Component.text("Something is in the way.", NamedTextColor.RED))
            return false
        }
        if (!switchingPlayers.add(player)) return false
        var failure: Throwable? = null
        try {
            exit(player)
            enterSeat(player, original.entity, destination)
            if (VehicleRegistry.ride(player)?.definition == destination) return true
            enterSeat(player, original.entity, original.definition)
            return false
        } catch (exception: Throwable) {
            failure = exception
            Cleanup(exception).attempt {
                forceExit(player)
                enterSeat(player, original.entity, original.definition)
            }
            throw exception
        } finally {
            switchingPlayers.remove(player)
            val cleanup = Cleanup(failure)
            cleanup.attempt { if (VehicleRegistry.ride(player) == null) VehicleSeatHotbar.close(player) }
            cleanup.attempt { VehicleSeatHotbar.refresh(original.entity) }
            cleanup.throwIfFailed()
        }
    }

    fun canEnterAsGunner(
        player: Player,
        entity: Entity,
        stationIndex: Int,
    ): Boolean {
        val definition = vehicle.gunnerSeats.getOrNull(stationIndex) ?: return false
        VehicleRegistry.occupant(entity, definition.id)?.let { reconcileOccupant(it.player) }
        return canEnter(player, entity) && VehicleRegistry.occupant(entity, definition.id) == null
    }

    fun canEnterAsDriver(
        player: Player,
        entity: Entity,
    ): Boolean = canEnter(player, entity) && !hasActiveDriver(entity)

    private fun canEnter(
        player: Player,
        entity: Entity,
    ): Boolean {
        reconcileOccupant(player)
        return !isForcedExit(player) &&
            !player.isDead &&
            Combat.playerStates[player]?.heldThrowable == null &&
            VehicleRegistry.ride(player) == null &&
            VehicleRegistry.runtime(entity)?.vehicle === vehicle &&
            !entity.isRemoved &&
            entity.instance != null &&
            entity.instance === player.instance &&
            player.vehicle == null
    }

    fun mount(
        player: Player,
        entity: Entity,
        definition: VehicleSeat,
    ) {
        val instance = entity.instance ?: return
        val index = vehicle.seats.indexOf(definition)
        val gunnerIndex = vehicle.gunnerSeats.indexOf(definition)
        val position = if (gunnerIndex >= 0) gunnerSeatWorldPosition(entity, gunnerIndex) else seatWorldPosition(entity, index)
        val seat = Entity(EntityType.ITEM_DISPLAY)
        val standIn = if (definition.standing) CrewStandIn(player) else null
        val view = position.withView(player.position.yaw, player.position.pitch)
        try {
            seat.setInstance(instance, seatEntityPosition(definition, seat, player, view))
            val meta = seat.entityMeta as ItemDisplayMeta
            meta.itemStack = ItemStack.AIR
            meta.posRotInterpolationDuration = 3
            meta.isHasNoGravity = true
            seat.spawn()
            standIn?.spawn(instance, view)
            VehicleRegistry.enter(player, entity, seat, definition, standIn)
            seat.addPassenger(player)
            // The stand-in replaces the seated player for every viewer, including their own F5 view.
            if (standIn != null) SelfInvisibility.hide(player, VISIBILITY_RULE_OWNER)
            if (standIn != null || (definition.invisible ?: vehicle.invisibleWhileRiding)) {
                hiddenOccupants.add(player)
                VisibilityRules.set(player, VISIBILITY_RULE_OWNER) { false }
            }
            LagCompensation.resetHistory(player)
            VehicleSeatHotbar.open(player)
            VehicleSeatHotbar.refresh(entity)
        } catch (failure: Throwable) {
            val cleanup = Cleanup(failure)
            cleanup.attempt { forceExit(player) }
            cleanup.attempt { if (!seat.isRemoved) seat.remove() }
            cleanup.attempt { standIn?.remove() }
            throw failure
        }
    }

    fun leave(ride: VehicleRide) {
        releaseSeat(ride) {
            VehicleExitPosition.move(
                ride.player,
                vehicle,
                ride.entity,
                ride.definition,
            ) { seatWorldPosition(ride.entity, ride.seatIndex) }
        }
    }

    companion object {
        private const val VISIBILITY_RULE_OWNER = "combat:vehicle-occupant"
        private val hiddenOccupants = HashSet<Player>()
        private val forcedExitPlayers = HashSet<Player>()
        private val switchingPlayers = HashSet<Player>()

        /** Complete independent restoration steps without losing the first failure. */
        private class Cleanup(
            var failure: Throwable? = null,
        ) {
            fun attempt(action: () -> Unit) {
                try {
                    action()
                } catch (exception: Throwable) {
                    val first = failure
                    if (first == null) {
                        failure = exception
                    } else if (first !== exception) {
                        first.addSuppressed(exception)
                    }
                }
            }

            fun throwIfFailed() {
                failure?.let { throw it }
            }
        }

        /** Standing crew ride a seat raised so their seated eyes match the stand-in's standing eyes. */
        private fun seatEntityPosition(
            definition: VehicleSeat,
            seat: Entity,
            player: Player,
            position: Pos,
        ): Pos = if (definition.standing) position.sub(EntityUtils.getPassengerPositionOffset(seat, player, 0)) else position

        /**
         * Moves a crew seat and any stand-in to [position], the crew position carrying the crew member's view.
         * An [eye] moves only the crew member's camera there; the stand-in stays at the crew position.
         * With a [facing], the crew member's own F5 figure faces that way instead of turning with their view.
         */
        fun follow(
            ride: VehicleRide,
            position: Pos,
            eye: Point? = null,
            facing: Pos? = null,
        ) {
            val seat =
                if (eye == null) {
                    seatEntityPosition(ride.definition, ride.seat, ride.player, position)
                } else {
                    Pos.fromPoint(eye).sub(0.0, TurretScope.eyeHeight(ride.player), 0.0).withView(position.yaw, position.pitch)
                }
            ride.seat.teleport(seat)
            ride.standIn?.follow(position, eye, facing)
        }

        /** Detach once, then attempt every restoration even when a prior step failed. */
        private fun releaseSeat(
            ride: VehicleRide,
            moveToExit: () -> Unit = {},
        ) {
            val player = ride.player
            if (VehicleRegistry.ride(player) !== ride) return
            val cleanup = Cleanup()

            // Removing the seat can reenter lifecycle listeners. They must see no active ride.
            cleanup.attempt { VehicleRegistry.leave(player) }
            ride.standIn?.let { standIn ->
                cleanup.attempt { standIn.remove() }
                cleanup.attempt { SelfInvisibility.show(player, VISIBILITY_RULE_OWNER) }
            }
            if (ride.role.usesWeapon) {
                cleanup.attempt { ride.runtime.magazine?.cancelReload() }
                cleanup.attempt { player.clearTitle() }
            }
            cleanup.attempt { LagCompensation.resetHistory(player) }
            cleanup.attempt { if (player.vehicle === ride.seat && ride.seat.instance != null) ride.seat.removePassenger(player) }
            cleanup.attempt { if (!ride.seat.isRemoved) ride.seat.remove() }
            if (cleanup.failure == null && !isForcedExit(player) && player !in switchingPlayers) cleanup.attempt(moveToExit)
            cleanup.attempt { if (hiddenOccupants.remove(player)) VisibilityRules.remove(player, VISIBILITY_RULE_OWNER) }
            if (player !in switchingPlayers) cleanup.attempt { VehicleSeatHotbar.close(player) }
            cleanup.attempt { ride.runtime.refreshCollisionViewers() }
            cleanup.attempt { VehicleSeatHotbar.refresh(ride.entity) }
            cleanup.throwIfFailed()
        }

        fun exit(player: Player) {
            val ride = VehicleRegistry.ride(player) ?: return
            if (ride.role.drives) ride.vehicle.onExit(player) else ride.vehicle.onGunnerExit(player)
        }

        private fun forceExit(player: Player) {
            val ride = VehicleRegistry.ride(player) ?: return
            if (!forcedExitPlayers.add(player)) return
            val cleanup = Cleanup()
            try {
                // Subclasses still need the ride while restoring cameras, flight state, and bounds.
                cleanup.attempt { exit(player) }
                // If a hook failed before reaching the base exit, run the same teardown here.
                cleanup.attempt { releaseSeat(ride) }
            } finally {
                forcedExitPlayers.remove(player)
            }
            cleanup.throwIfFailed()
        }

        fun isForcedExit(player: Player): Boolean = player in forcedExitPlayers

        fun activeRide(player: Player): VehicleRide? {
            val ride = VehicleRegistry.ride(player) ?: return null
            val entity = ride.entity
            val seat = ride.seat
            return ride.takeIf {
                VehicleRegistry.runtime(entity) === ride.runtime &&
                    !entity.isRemoved &&
                    !seat.isRemoved &&
                    entity.instance != null &&
                    entity.instance === player.instance &&
                    seat.instance === player.instance &&
                    player.vehicle === seat &&
                    player in seat.passengers
            }
        }

        fun reconcileOccupants() {
            VehicleRegistry.rides().forEach { reconcileOccupant(it.player) }
        }

        fun reconcileOccupant(player: Player) {
            if (VehicleRegistry.ride(player) != null && activeRide(player) == null) forceExit(player)
        }

        fun invalidateEntity(entity: Entity) {
            VehicleRegistry
                .rides()
                .filter { it.entity === entity || it.seat === entity || it.player === entity }
                .forEach { forceExit(it.player) }
        }

        fun hasActiveDriver(entity: Entity): Boolean {
            val ride = VehicleRegistry.driverOf(entity) ?: return false
            reconcileOccupant(ride.player)
            return VehicleRegistry.driverOf(entity)?.let { activeRide(it.player) != null } == true
        }

        fun shutdown() {
            val failures = ArrayList<Throwable>()

            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (exception: Throwable) {
                    failures.add(exception)
                }
            }

            VehicleRegistry.all().forEach { runtime -> cleanup { runtime.vehicle.unload(runtime.entity) } }
            VehicleRegistry.rides().forEach { ride -> cleanup { forceExit(ride.player) } }
            cleanup(VehicleCameraDistance::shutdown)
            VehicleRegistry.rides().forEach { ride -> cleanup { ride.seat.remove() } }
            VehicleRegistry.rides().forEach { ride -> cleanup { ride.standIn?.remove() } }
            VehicleRegistry.all().forEach { runtime -> cleanup { runtime.entity.remove() } }
            hiddenOccupants.toList().forEach { player -> cleanup { VisibilityRules.remove(player, VISIBILITY_RULE_OWNER) } }
            cleanup(VehicleRegistry::clear)
            hiddenOccupants.clear()
            forcedExitPlayers.clear()
            switchingPlayers.clear()
            cleanup(VehicleSeatHotbar::shutdown)

            if (failures.isNotEmpty()) {
                throw IllegalStateException("Vehicle shutdown completed with ${failures.size} cleanup failure(s)").apply {
                    failures.forEach(::addSuppressed)
                }
            }
        }
    }
}
