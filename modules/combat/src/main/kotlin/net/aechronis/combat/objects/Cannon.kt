package net.aechronis.combat.objects

import net.aechronis.combat.constants.Tags
import net.aechronis.combat.listeners.KeyPressListener
import net.aechronis.combat.utils.rotatePoint
import net.kyori.adventure.text.Component
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.Player
import net.minestom.server.instance.Instance
import net.minestom.server.particle.Particle
import kotlin.Throwable
import kotlin.math.roundToInt

/**
 * Slowly movable artillery operated while standing behind the carriage.
 * Move forward/back to push/pull, left/right to steer, look to aim, jump to fire,
 * and sneak to release control. Holding right-click looks along the barrel from [sightOffset],
 * where the crosshair marks the direction the shell leaves the muzzle. Barrel models share the
 * carriage origin; [barrelTipOffset] and [sightOffset] are measured in world units from that origin
 * and follow the barrel's traverse and elevation.
 * With an [operatorEye], an offset from the barrel, the operator walks round with the barrel and looks along it.
 * [operatorArms] are the operator's own arms, moving like [barrelParts] and shown to them in first person.
 * [emptyBodyModel] replaces the body while no round is loaded; [barrelParts] move as the cannon reloads.
 * With [partsOnCarriage] neither parts nor arms follow the aim. With a [throwing], a shot is thrown by those parts.
 */
class Cannon(
    name: String,
    itemName: Component,
    itemLore: List<Component> = emptyList(),
    itemModel: String = "${Tags.NAMESPACE}:$name",
    model: String = "${Tags.NAMESPACE}:$name",
    bodyModel: String = "$model-body",
    val barrelModel: String = "$model-barrel",
    val emptyBodyModel: String = bodyModel,
    val barrelParts: List<BarrelPart> = emptyList(),
    scale: Double,
    hitbox: Hitbox,
    health: Health,
    placeTime: Long = 1000,
    val traverseSpeed: Float = 3f,
    val minPitch: Float = -60f,
    val maxPitch: Float = 10f,
    val projectileModel: String = "$model-shell",
    val projectileName: Component = Component.text("Cannon"),
    val projectileSpeed: Double = 4.0,
    /** Downward speed gained each tick, in blocks per tick. */
    val projectileGravity: Double = 0.05,
    val projectileExplosionRadius: Int = 4,
    val projectileExplosionFire: Double = 0.1,
    val projectileExplosionDamage: Float = 20f,
    override val ammo: Ammo,
    override val maxAmmo: Int = 1,
    val barrelTipOffset: Vec = Vec(0.0, 0.0, 5.0),
    override val reloadTime: Long = 20000,
    seats: List<VehicleSeat> =
        listOf(
            VehicleSeat(
                "operator",
                "Artillery operator",
                VehicleSeatRole.OPERATOR,
                Vec(
                    0.0,
                    -hitbox.getGroundOffset(),
                    (hitbox.parts.minOfOrNull { it.offset.z - it.size.z } ?: 0.0) - 0.5,
                ),
                standing = true,
            ),
        ),
    invisibleWhileRiding: Boolean = false,
    invulnerableWhileRiding: Boolean = false,
    val projectileTrailParticle: Particle? = Particle.ELECTRIC_SPARK,
    val projectileTrailSpacing: Double = 1.0,
    val projectileTrailMaxParticles: Int = 96,
    val projectileMaxRange: Double = 128.0,
    moveSpeed: Double = 0.04,
    turnSpeed: Float = 1f,
    animatedParts: List<AnimatedPart> = emptyList(),
    val maxYaw: Float = 180f,
    collisionHitbox: ShulkerHitbox = ShulkerHitbox.fromHitbox(hitbox),
    // On a line parallel to the bore, so the crosshair marks the firing direction.
    val sightOffset: Vec = Vec(barrelTipOffset.x, barrelTipOffset.y + 0.25, 0.0),
    val operatorEye: Vec? = null,
    val operatorArms: List<BarrelPart> = emptyList(),
    /** Pitch at which the operator's figure works on parts that stay on the carriage, for the same input as a part's pose. */
    val operatorPitch: (reloaded: Double, aim: Double) -> Float = { _, _ -> 0f },
    val partsOnCarriage: Boolean = false,
    val throwing: Throw? = null,
    siege: SiegeImpact? = null,
) : FieldPiece(
        name = name,
        itemName = itemName,
        itemLore = itemLore,
        itemModel = itemModel,
        model = bodyModel,
        scale = scale,
        hitbox = hitbox,
        health = health,
        placeTime = placeTime,
        seats = seats,
        invisibleWhileRiding = invisibleWhileRiding,
        invulnerableWhileRiding = invulnerableWhileRiding,
        moveSpeed = moveSpeed,
        turnSpeed = turnSpeed,
        animatedParts = animatedParts,
        collisionHitbox = collisionHitbox,
    ),
    ArmedVehicle {
    private data class CannonRuntime(
        val barrel: Entity,
        var showsLoaded: Boolean = true,
        var parts: BarrelParts? = null,
        var arms: BarrelParts? = null,
        /** The operator's own torso and legs, for when they look down. */
        var figure: BarrelParts? = null,
        /** Ticks since the throw began, until its projectile leaves. */
        var throwTicks: Int? = null,
    )

    private val runtimes = HashMap<Entity, CannonRuntime>()
    private val aiming = FieldPieceAiming(traverseSpeed, maxYaw, minPitch, maxPitch)

    private val projectileLauncher =
        VehicleProjectileLauncher(
            barrelTipOffset = barrelTipOffset,
            model = projectileModel,
            name = projectileName,
            speed = projectileSpeed,
            explosionRadius = projectileExplosionRadius,
            explosionFire = projectileExplosionFire,
            explosionDamage = projectileExplosionDamage,
            ammoType = ammo.ammoType,
            trailParticle = projectileTrailParticle,
            trailSpacing = projectileTrailSpacing,
            trailMaxParticles = projectileTrailMaxParticles,
            maxRange = projectileMaxRange,
            siege = siege,
            gravity = projectileGravity,
        )

    init {
        require(traverseSpeed.isFinite() && traverseSpeed > 0f) { "Cannon traverseSpeed must be positive and finite" }
        require(maxYaw.isFinite() && maxYaw in 0f..180f) { "Cannon maxYaw must be within 0 to 180 degrees" }
        require(minPitch.isFinite() && maxPitch.isFinite() && minPitch >= -90f && maxPitch <= 90f && minPitch <= maxPitch) {
            "Cannon pitch limits must be ordered within -90 to 90 degrees"
        }
        require(reloadTime >= 0) { "Cannon reloadTime must not be negative" }
        require(maxAmmo > 0) { "Cannon maxAmmo must be greater than zero" }
        require(projectileSpeed > 0.0 && projectileSpeed.isFinite()) {
            "Cannon projectileSpeed must be positive and finite"
        }
        require(projectileTrailSpacing > 0.0 && projectileTrailSpacing.isFinite()) {
            "Cannon projectileTrailSpacing must be positive and finite"
        }
        require(projectileTrailMaxParticles >= 2) { "Cannon projectileTrailMaxParticles must be at least two" }
        require(projectileMaxRange > 0.0 && projectileMaxRange.isFinite()) {
            "Cannon projectileMaxRange must be positive and finite"
        }
    }

    override fun spawn(
        instance: Instance,
        pos: Pos,
    ): Entity {
        // spawn the body via the normal vehicle spawn
        val body = super.spawn(instance, pos)
        val barrel = VehicleDisplayEntity(body)
        runtimes[body] = CannonRuntime(barrel)
        try {
            barrel.spawnWeaponDisplay(
                body.instance,
                body.position.withView(body.position.yaw, 0f.coerceIn(minPitch, maxPitch)),
                barrelModel,
                scale,
            )
            if (barrelParts.isNotEmpty()) {
                runtimes.getValue(body).parts =
                    BarrelParts(barrelParts, body, partsPosition(body, barrel.position), scale, throwTicks = throwing?.ticks ?: 0)
            }
            return body
        } catch (failure: Throwable) {
            runCatching { removeRuntimeEntity(body) }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    override fun onTick(player: Player) {
        super.onTick(player)
        val entity = driverEntity(player) ?: return
        val runtime = runtimes[entity] ?: return
        val barrel = runtime.barrel
        val pos = entity.position
        val view =
            when {
                throwing == null -> player.position
                // The parts already move for one elevation once a throw has begun.
                runtime.throwTicks != null -> player.position.withPitch(barrel.position.pitch)
                // A level view aims at the lowest elevation, so that looking up from there raises it at once.
                else -> player.position.withPitch(player.position.pitch + maxPitch)
            }
        val barrelPos = aiming.step(pos, barrel.position, view)
        barrel.teleport(barrelPos)
        val partsPos = partsPosition(entity, barrelPos)
        runtime.parts?.follow(partsPos)
        if (operatorArms.isNotEmpty()) {
            val arms =
                runtime.arms ?: BarrelParts(
                    operatorArms,
                    entity,
                    partsPos,
                    PLAYER_MODEL_SCALE,
                    // Without an eye of their own the operator looks from their station.
                    operatorEye ?: seats.first { it.role.usesWeapon }.offset.add(0.0, player.eyeHeight, 0.0),
                    player,
                    throwing?.ticks ?: 0,
                ).also { runtime.arms = it }
            arms.follow(partsPos)
            val eye = operatorEye?.let { barrelPoint(entity, it) } ?: getSeatWorldPos(entity, 0).add(0.0, player.eyeHeight, 0.0)
            val figurePos = eye.asPos().withView(partsPos.yaw, 0f)
            val figure =
                runtime.figure ?: BarrelParts(
                    listOf(OPERATOR_BODY),
                    entity,
                    figurePos,
                    PLAYER_MODEL_SCALE,
                    viewer = player,
                ).also { runtime.figure = it }
            figure.follow(figurePos)
            figure.update(1.0, 0.0)
        }

        // fire
        val inputEvent = KeyPressListener.playerInputEvent[player]
        val thrownFor = runtime.throwTicks?.plus(1)
        if (thrownFor != null) {
            runtime.throwTicks = thrownFor
            if (thrownFor >= requireNotNull(throwing).launchTick) {
                runtime.throwTicks = null
                fire(player, entity, pos, barrelPos.yaw, barrelPos.pitch)
            }
        } else if (inputEvent?.isHoldingJumpKey == true) {
            if (throwing == null) {
                fire(player, entity, pos, barrelPos.yaw, barrelPos.pitch)
            } else if (hasReadyAmmo(player, entity)) {
                runtime.throwTicks = 0
                runtime.parts?.startThrow()
                runtime.arms?.startThrow()
            }
        }
        showLoaded(entity, aim = ((maxPitch - barrelPos.pitch) / (maxPitch - minPitch)).toDouble())
    }

    override fun onExit(player: Player) {
        driverEntity(player)?.let { entity ->
            val runtime = runtimes[entity] ?: return@let
            runtime.arms?.remove()
            runtime.arms = null
            runtime.figure?.remove()
            runtime.figure = null
            // A round still in the sling stays loaded.
            if (runtime.throwTicks != null) runtime.parts?.stopThrow()
            runtime.throwTicks = null
        }
        super.onExit(player)
    }

    // A vehicle can be placed or restored empty.
    override fun onUnoccupiedTick(entity: Entity) = showLoaded(entity, aim = 1.0)

    private fun showLoaded(
        entity: Entity,
        aim: Double,
    ) {
        val runtime = runtimes[entity] ?: return
        val loaded = (getAmmo(entity) ?: return) > 0
        val reloaded = if (loaded) 1.0 else reloadProgress(entity)
        val partsAim = if (throwing == null) 0.0 else aim
        runtime.parts?.update(reloaded, partsAim)
        runtime.arms?.update(reloaded, partsAim)
        if (operatorArms.isNotEmpty()) {
            VehicleRegistry.driverOf(entity)?.standIn?.raiseArms(heaving = reloaded > 0.0 && reloaded < 1.0)
        }
        if (runtime.showsLoaded == loaded) return
        runtime.showsLoaded = loaded
        entity.showModel(if (loaded) model else emptyBodyModel)
    }

    private fun reloadProgress(entity: Entity): Double {
        val startedAt = VehicleRegistry.runtime(entity)?.magazine?.reloadStartedAt ?: return 0.0
        return ((System.currentTimeMillis() - startedAt).toDouble() / reloadTime.coerceAtLeast(1)).coerceIn(0.0, 1.0)
    }

    override fun sightEye(entity: Entity): Point? = barrelPoint(entity, sightOffset)

    /** A thrown shot leaves far above the operator's view, so show how far up it is aimed. */
    override fun crewTelemetry(player: Player): String? {
        if (throwing == null) return null
        val barrel = driverEntity(player)?.let { runtimes[it] }?.barrel ?: return null
        return "Aim: ${-barrel.position.pitch.roundToInt()}°"
    }

    override fun cameraEye(
        player: Player,
        entity: Entity,
    ): Point? = super.cameraEye(player, entity) ?: operatorEye?.let { barrelPoint(entity, it) }

    override fun standInFacing(
        player: Player,
        entity: Entity,
    ): Pos? =
        when {
            operatorEye != null -> runtimes[entity]?.barrel?.position
            operatorArms.isNotEmpty() ->
                runtimes[entity]?.parts?.takeIf { it.reloaded.isFinite() }.let {
                    entity.position.withPitch(if (it == null) 0f else operatorPitch(it.reloaded, it.aim))
                }
            else -> null
        }

    override fun getSeatWorldPos(
        entity: Entity,
        seatIndex: Int,
    ): Pos {
        val barrel = runtimes[entity]?.barrel?.position
        if (operatorEye == null || barrel == null) return super.getSeatWorldPos(entity, seatIndex)
        return entity.position.add(rotatePoint(seats[seatIndex].offset, barrel.yaw, 0f, 0f))
    }

    private fun partsPosition(
        entity: Entity,
        barrel: Pos,
    ): Pos = if (partsOnCarriage) entity.position.withPitch(0f) else barrel

    private fun barrelPoint(
        entity: Entity,
        offset: Vec,
    ): Point? =
        runtimes[entity]?.barrel?.position?.let { barrel ->
            entity.position.add(rotatePoint(offset, barrel.yaw, barrel.pitch, 0f))
        }

    private fun fire(
        player: Player,
        body: Entity,
        barrelPos: Pos,
        yaw: Float,
        pitch: Float,
    ) {
        if (!hasReadyAmmo(player, body)) return

        if (projectileLauncher.fire(player, body, barrelPos, yaw, pitch)) {
            consumeAmmo(body, reloadAfterShot = true)
        }
    }

    override fun cleanupRuntime(entity: Entity) {
        try {
            runtimes.remove(entity)?.let {
                try {
                    it.parts?.remove()
                    it.arms?.remove()
                    it.figure?.remove()
                } finally {
                    removeWeaponDisplays(it.barrel)
                }
            }
        } finally {
            super.cleanupRuntime(entity)
        }
    }

    private companion object {
        /** A player model's pixels are this much smaller than an item model's. */
        const val PLAYER_MODEL_SCALE = 0.9375

        /** Its middle is 12 pixels above the feet, and it stands back so that the eyes look down its front. */
        val OPERATOR_BODY =
            BarrelPart("aechronis:crew-body") { _, _ -> BarrelPart.Pose(Vec(0.0, 12 * PLAYER_MODEL_SCALE / 16 - 1.62, -0.36)) }
    }
}
