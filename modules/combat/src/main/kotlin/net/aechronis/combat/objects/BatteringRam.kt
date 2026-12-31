package net.aechronis.combat.objects

import net.aechronis.combat.constants.Tags
import net.aechronis.combat.listeners.KeyPressListener
import net.aechronis.combat.utils.Message
import net.aechronis.combat.utils.Ray
import net.aechronis.combat.utils.rotatePoint
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.title.Title
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.sound.SoundEvent

/**
 * A roofed ram walked forward by its crew, who cannot be hurt while they are under it.
 * The driver steers like a [FieldPiece] and jumps to swing. The beam breaks a plus of blocks, or damages the vehicle,
 * that is straight ahead within [reach] of [beamOffset].
 * It moves and swings only with [minCrew] aboard, and [speedByCrew] makes it faster with more.
 */
class BatteringRam(
    name: String,
    itemName: Component,
    itemLore: List<Component> = emptyList(),
    itemModel: String = "${Tags.NAMESPACE}:$name",
    model: String = "${Tags.NAMESPACE}:$name",
    val drawnModel: String = "$model-drawn",
    val strikeModel: String = "$model-strike",
    scale: Double,
    hitbox: Hitbox,
    health: Health,
    placeTime: Long,
    seats: List<VehicleSeat>,
    /** Blocks per tick with the fewest crew that can move it, then with each one more. */
    val speedByCrew: List<Double>,
    turnSpeed: Float = 1f,
    /** Milliseconds from one swing to the next. */
    val swingCooldown: Long,
    /** Where the search for something to hit starts: the beam's height at the front of the hull. */
    val beamOffset: Vec,
    val reach: Double,
    val vehicleDamage: Float,
    val sightOffset: Vec,
    collisionHitbox: ShulkerHitbox = ShulkerHitbox.fromHitbox(hitbox),
) : FieldPiece(
        name = name,
        itemName = itemName,
        itemLore = itemLore,
        itemModel = itemModel,
        model = model,
        scale = scale,
        hitbox = hitbox,
        health = health,
        placeTime = placeTime,
        seats = seats,
        invulnerableWhileRiding = true,
        moveSpeed = speedByCrew.first(),
        turnSpeed = turnSpeed,
        collisionHitbox = collisionHitbox,
    ) {
    private class Swing(
        val player: Player,
        val startedAt: Long,
        var pose: String,
    )

    private val swings = HashMap<Entity, Swing>()

    /** The last speed is for a full crew, so this is how many must be aboard for the first one. */
    val minCrew: Int = seats.size - speedByCrew.size + 1

    init {
        require(speedByCrew.size <= seats.size) { "A ram cannot have more speeds than seats" }
        require(speedByCrew.all { it > 0.0 && it <= 0.1 }) { "Ram speeds must be in (0, 0.1] blocks per tick" }
        require(swingCooldown >= REST_MILLIS) { "Ram swingCooldown must cover the whole swing" }
        // Packing a ram up forgets its swing, so doing that must not be faster than waiting.
        require(placeTime * 2 >= swingCooldown) { "Ram placeTime must be at least half of swingCooldown" }
    }

    override fun moveSpeed(entity: Entity): Double = speedByCrew.getOrElse(crewCount(entity) - minCrew) { 0.0 }

    override fun crewTelemetry(player: Player): String? {
        val crew = crewCount(VehicleRegistry.ride(player)?.entity ?: return null)
        return if (crew < minCrew) "Crew $crew/$minCrew" else null
    }

    override fun sightEye(entity: Entity): Point = entity.position.add(rotatePoint(sightOffset, entity.position.yaw, 0f, 0f))

    override fun onTick(player: Player) {
        super.onTick(player)
        val entity = driverEntity(player) ?: return
        val now = System.currentTimeMillis()
        val elapsed = swings[entity]?.let { now - it.startedAt }
        if (elapsed != null && elapsed < swingCooldown) {
            val progress = Message.progressBar(elapsed.toDouble() / swingCooldown).shadowColor(ShadowColor.none())
            player.showTitle(Title.title(Component.empty(), progress, 0, 3, 10))
        } else if (KeyPressListener.playerInputEvent[player]?.isHoldingJumpKey == true && crewCount(entity) >= minCrew) {
            swings[entity] = Swing(player, now, drawnModel)
            entity.showModel(drawnModel)
        }
        updateSwing(entity)
    }

    // A swing finishes even if the driver leaves during it.
    override fun onUnoccupiedTick(entity: Entity) = updateSwing(entity)

    private fun updateSwing(entity: Entity) {
        val swing = swings[entity] ?: return
        val elapsed = System.currentTimeMillis() - swing.startedAt
        val pose =
            when {
                elapsed < STRIKE_MILLIS -> drawnModel
                elapsed < REST_MILLIS -> strikeModel
                else -> model
            }
        if (pose == swing.pose) return
        // A slow tick can skip the strike pose, but never the strike.
        val strikes = swing.pose == drawnModel
        swing.pose = pose
        entity.showModel(pose)
        if (strikes) strike(entity, swing.player)
    }

    private fun strike(
        entity: Entity,
        player: Player,
    ) {
        val instance = entity.instance ?: return
        val origin = entity.position.add(rotatePoint(beamOffset, entity.position.yaw, 0f, 0f))
        val direction = rotatePoint(Vec(0.0, 0.0, 1.0), entity.position.yaw, 0f, 0f)
        // People do not stop the beam, so nobody can shield a wall by standing in front of it.
        val ignored = instance.entities.filterIsInstance<LivingEntity>().toSet() + entity
        val impact = firstProjectileImpact(Ray(origin, direction.mul(reach)), instance, ignored) ?: return
        instance.playSound(Sound.sound(SoundEvent.ENTITY_ZOMBIE_ATTACK_WOODEN_DOOR, Sound.Source.BLOCK, 1f, 0.7f), impact.point)
        val hull = impact.vehicle
        if (hull != null) {
            VehicleRegistry.runtime(hull)?.vehicle?.takeDamage(hull, AmmoTypes.SIEGE, vehicleDamage, player, itemName)
            return
        }
        Explosion.siege(
            instance = instance,
            pos = impact.point.asPos(),
            radius = 0,
            damage = 0f,
            source = player,
            weapon = itemName,
            ammoType = AmmoTypes.SIEGE,
            vehicleDamage = 0f,
            blocks = SiegeImpact.blocksAt(impact.point, direction, SiegeImpact.plus(direction)),
        )
    }

    private fun crewCount(entity: Entity): Int = VehicleRegistry.ridesOf(entity).size

    override fun cleanupRuntime(entity: Entity) {
        swings.remove(entity)
        super.cleanupRuntime(entity)
    }

    private companion object {
        const val STRIKE_MILLIS = 600L
        const val REST_MILLIS = 1_200L
    }
}
