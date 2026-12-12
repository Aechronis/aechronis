package net.aechronis.combat.tasks

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.ArmedVehicle
import net.aechronis.combat.objects.Boat
import net.aechronis.combat.objects.Car
import net.aechronis.combat.objects.Gun
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Plane
import net.aechronis.combat.objects.VehicleRegistry
import net.aechronis.combat.objects.VehicleRide
import net.aechronis.combat.objects.VehicleSeatHotbar
import net.aechronis.combat.objects.VehicleSeatRole
import net.aechronis.server.modules.ModuleScheduler
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.luckperms.api.LuckPermsProvider
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.timer.TaskSchedule
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

object ActionBarManager {
    // run scheduler updating action bar
    fun start() {
        ModuleScheduler
            .buildTask {
                for (player in MinecraftServer.getConnectionManager().onlinePlayers) {
                    updateActionBar(player)
                }
            }.repeat(TaskSchedule.tick(1))
            .schedule()
    }

    fun updateActionBar(player: Player) {
        val ride = VehicleRegistry.driver(player) ?: VehicleRegistry.gunner(player)
        val vehicleTelemetry = ride?.let(::vehicleTelemetry)
        val vehicle = ride?.vehicle
        val gun = if (VehicleSeatHotbar.isActive(player)) null else Item.getFromItemStack(player.itemInMainHand) as? Gun
        val ammo =
            gun
                ?.takeIf {
                    vehicle !is ArmedVehicle && ride?.role != VehicleSeatRole.GUNNER && Combat.playerStates[player]?.reloadTask == null
                }?.ammoText(player)

        val actionBar =
            when {
                vehicleTelemetry != null && ammo != null -> vehicleTelemetry.append(ammo)
                vehicleTelemetry != null -> vehicleTelemetry
                ammo != null -> ammo
                else -> null
            }
        // This runs every tick and is the only writer of the staff mode warning (StaffModeHud no longer sends it),
        // so the warning and combat text share one bar instead of overwriting each other.
        val bar =
            when {
                !staffModeOn(player) -> actionBar ?: return
                actionBar == null -> staffModeWarning
                else -> Component.textOfChildren(staffModeWarning, Component.space(), actionBar)
            }
        player.sendActionBar(bar)
    }

    private val staffModeWarning = Component.text("STAFFMODE: DO NOT PVP", NamedTextColor.RED, TextDecoration.BOLD)

    // Last known staff mode state, so a failed LuckPerms lookup keeps the warning instead of dropping it.
    // ponytail: entries of players who quit while staff mode was on stay until reload, a UUID each.
    private val staffModeKnown: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    internal fun staffModeOn(player: Player): Boolean =
        runCatching {
            LuckPermsProvider
                .get()
                .contextManager
                .getContext(player)
                .contains("staffmode", "true")
                .also { if (it) staffModeKnown += player.uuid else staffModeKnown -= player.uuid }
        }.getOrElse { player.uuid in staffModeKnown }

    private fun vehicleTelemetry(ride: VehicleRide): Component? {
        val player = ride.player
        val vehicle = ride.vehicle
        val entity = ride.entity
        val runtime = ride.runtime
        val health = vehicle.healthStatus(entity) ?: return null
        val armament = (vehicle as? Boat)?.armament
        val station = (vehicle as? Boat)?.weaponStatus(player)
        val movementTelemetry =
            when {
                ride.role.drives && vehicle is Plane ->
                    formatPlaneTelemetry(
                        vehicle.speed,
                        vehicle.currentThrottle(player),
                        vehicle.maxThrottle,
                    )
                ride.role.drives && vehicle is Car -> formatCarTelemetry(vehicle.currentSpeed(player))
                else -> vehicle.crewTelemetry(player)
            }
        val healthText = String.format(Locale.ROOT, "Health: [%.0f/%.0f]", health.first, health.second)
        val ammoText =
            when {
                armament != null && station != null -> {
                    val inventoryShots = armament.ammo[player] * armament.maxAmmo
                    "Ammo: ${station.second} | $inventoryShots"
                }
                vehicle is ArmedVehicle && ride.role.usesWeapon -> {
                    val currentAmmo = runtime.ammo ?: vehicle.maxAmmo
                    val inventoryShots = vehicle.ammo[player] * vehicle.maxAmmo
                    "Ammo: $currentAmmo | $inventoryShots"
                }
                else -> null
            }
        val text = listOfNotNull(ride.definition.name, movementTelemetry, healthText, ammoText).joinToString(" ")
        return Component.text(text, NamedTextColor.GRAY)
    }

    internal fun formatPlaneTelemetry(
        topSpeedPerTick: Double,
        throttle: Float,
        maxThrottle: Float,
    ): String {
        val throttleFraction = throttle / maxThrottle
        return String.format(
            Locale.ROOT,
            "[%.1f blocks/s | %.0f%% throttle]",
            topSpeedPerTick * throttleFraction * TICKS_PER_SECOND,
            throttleFraction * 100,
        )
    }

    internal fun formatCarTelemetry(speedPerTick: Float): String =
        String.format(
            Locale.ROOT,
            "[%.1f blocks/s]",
            abs(speedPerTick) * TICKS_PER_SECOND,
        )

    private const val TICKS_PER_SECOND = 20
}
