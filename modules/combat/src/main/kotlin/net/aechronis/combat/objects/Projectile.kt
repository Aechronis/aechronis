package net.aechronis.combat.objects

import net.aechronis.combat.utils.Mounts
import net.aechronis.combat.utils.Particles
import net.aechronis.combat.utils.Ray
import net.kyori.adventure.text.Component
import net.minestom.server.coordinate.Point
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.metadata.display.ItemDisplayMeta
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.particle.Particle

class Projectile private constructor(
    val instance: Instance,
    val pos: Pos,
    val model: String,
    val direction: Vec,
    val speed: Double = 1.0,
    val explosionRadius: Int = 4,
    val explosionFire: Double = .33,
    val gravity: Double = 0.05,
    val explosionDamage: Float = 20f,
    val source: Player? = null,
    val weapon: Component? = null,
    val ammoType: AmmoTypes? = null,
    val trailParticle: Particle? = null,
    val trailSpacing: Double = 1.0,
    val trailMaxParticles: Int = 96,
    val maxRange: Double? = null,
    private val bypassDamageImmunity: Boolean,
    private val ignoredEntities: Set<Entity>,
    private val catchesFire: Boolean,
    /** Gets the entity hit, the point, whether it was alight, and the vehicle hit. */
    private val onImpact: ((LivingEntity?, Point, Boolean, Entity?) -> Unit)?,
    vanillaArrow: Boolean = false,
    criticalArrow: Boolean = false,
    private val vanillaFlight: Boolean = vanillaArrow,
    private val siege: SiegeImpact? = null,
) {
    constructor(
        instance: Instance,
        pos: Pos,
        model: String,
        direction: Vec,
        speed: Double = 1.0,
        explosionRadius: Int = 4,
        explosionFire: Double = .33,
        gravity: Double = 0.05,
        explosionDamage: Float = 20f,
        source: Player? = null,
        weapon: Component? = null,
        ammoType: AmmoTypes? = null,
        trailParticle: Particle? = null,
        trailSpacing: Double = 1.0,
        trailMaxParticles: Int = 96,
        maxRange: Double? = null,
        catchesFire: Boolean = false,
        /** Shows and flies a real arrow instead of [model], with vanilla's drag, and sticks in blocks. */
        vanillaArrow: Boolean = false,
        criticalArrow: Boolean = false,
        vanillaFlight: Boolean = vanillaArrow,
        onImpact: ((LivingEntity?, Point, Boolean, Entity?) -> Unit)? = null,
    ) : this(
        instance,
        pos,
        model,
        direction,
        speed,
        explosionRadius,
        explosionFire,
        gravity,
        explosionDamage,
        source,
        weapon,
        ammoType,
        trailParticle,
        trailSpacing,
        trailMaxParticles,
        maxRange,
        false,
        emptySet(),
        catchesFire,
        onImpact,
        vanillaArrow,
        criticalArrow,
        vanillaFlight,
    )

    private val arrow = if (vanillaArrow) ArrowEntity(source, criticalArrow, direction.mul(speed)) else null
    private val trident = vanillaFlight && !vanillaArrow
    private var bounced = false

    // A rider shoots from above their own mount and must not hit it.
    private val passesThrough = ignoredEntities + listOfNotNull(source, (source as? Player)?.let(Mounts::mount))
    private var facing: Vec = direction
    private var stuckTicks = 0
    private var flownTicks = 0
    private val entity: Entity
    private var velocity: Vec = direction.mul(speed)
    private var travelledDistance = 0.0
    private var burning = false
    var isActive = true

    init {
        require(speed.isFinite() && speed > 0.0) { "Projectile speed must be positive and finite" }
        require(gravity.isFinite()) { "Projectile gravity must be finite" }
        require(trailSpacing.isFinite() && trailSpacing > 0.0) { "Projectile trailSpacing must be positive and finite" }
        require(trailMaxParticles >= 2) { "Projectile trailMaxParticles must be at least two" }
        require(maxRange == null || (maxRange.isFinite() && maxRange > 0.0)) {
            "Projectile maxRange must be positive and finite when set"
        }
        this.entity = arrow?.also { it.setInstance(instance, ArrowEntity.arrowView(pos, velocity)) } ?: spawnDisplay()

        activeProjectiles.add(this)
    }

    private fun spawnDisplay(): Entity {
        val itemDisplay = Entity(EntityType.ITEM_DISPLAY)

        itemDisplay.setInstance(instance, pos.withDirection(velocity))

        val meta = itemDisplay.entityMeta as ItemDisplayMeta

        meta.itemStack = ItemStack.of(Material.BONE).withItemModel(model)

        meta.isHasNoGravity = true

        // Two steps keep the speed steady when a teleport reaches the client a tick early or late.
        meta.posRotInterpolationDuration = 2

        itemDisplay.spawn()

        return itemDisplay
    }

    fun onTick() {
        if (!isActive) return
        if (stuckTicks > 0) {
            if (--stuckTicks == 0) discard()
            return
        }

        val currentPos = entity.position

        // Accelerate downward so the projectile arcs over time, then limit this tick to its
        // remaining range. This keeps both collision and the visual trail on the same path.
        // Vanilla flight instead moves first, then slows and falls, as the client simulates it.
        if (!vanillaFlight) velocity = velocity.sub(0.0, gravity, 0.0)
        val remainingRange = maxRange?.let { it - travelledDistance }
        if (remainingRange != null && remainingRange <= 0.0) {
            expire()
            return
        }
        val movement =
            if (remainingRange != null && velocity.length() > remainingRange) {
                velocity.normalize().mul(remainingRange)
            } else {
                velocity
            }
        val nextPos = currentPos.add(movement)

        // Vanilla's arrow hit margin grows with flight time.
        val margin = if (vanillaFlight) ((++flownTicks - 2) / 20.0).coerceIn(0.0, MAX_ARROW_MARGIN) else 0.0
        val path = Ray(currentPos, movement)
        // A trident that already hit someone falls through everyone else.
        val ignored = if (bounced) instance.entities else passesThrough
        val impact = firstProjectileImpact(path, instance, ignored, margin)
        val trailEnd = impact?.point?.asPos() ?: nextPos
        trailParticle?.let { particle ->
            Particles.particleLine(instance, particle, currentPos, trailEnd, trailSpacing, trailMaxParticles)
        }
        if (catchesFire) {
            burning = burningAfter(Ray(currentPos, trailEnd.sub(currentPos).asVec()), instance, burning)
            if (burning) Particles.particleLine(instance, Particle.FLAME, currentPos, trailEnd)
        }
        travelledDistance += currentPos.distance(trailEnd)

        if (impact != null) {
            if (onImpact != null) {
                val inBlock =
                    impact.entity == null &&
                        !instance.getBlock(impact.point.add(movement.normalize().mul(0.01))).air()
                if (arrow != null && inBlock) {
                    arrow.stick(trailEnd, movement)
                    stuckTicks = STUCK_ARROW_TICKS
                } else if (trident && inBlock) {
                    entity.teleport(trailEnd.sub(movement.normalize().mul(0.05)).withDirection(facing))
                    stuckTicks = STUCK_ARROW_TICKS
                } else if (trident && impact.entity != null) {
                    bounced = true
                    velocity = movement.mul(TRIDENT_BOUNCE).mul(ARROW_DRAG).sub(0.0, gravity, 0.0)
                    entity.teleport(trailEnd.withDirection(facing))
                } else {
                    discard()
                }
                onImpact(impact.entity, impact.point, burning, impact.vehicle)
            } else if (siege != null) {
                discard()
                siege.land(impact, instance, movement, explosionRadius, explosionDamage, source, weapon, ammoType)
            } else {
                detonate(trailEnd)
            }
            return
        }
        if (remainingRange != null && travelledDistance >= maxRange) {
            expire()
            return
        }

        // chunk is loaded
        if (!instance.isChunkLoaded(nextPos)) {
            expire()
            return
        }

        if (vanillaFlight) {
            val drag = if (arrow != null && isWater(instance.getBlock(currentPos))) ARROW_WATER_DRAG else ARROW_DRAG
            velocity = movement.mul(drag).sub(0.0, gravity, 0.0)
        }
        if (arrow != null) {
            arrow.moveTo(nextPos, velocity)
            return
        }

        // Vanilla turns a trident a fifth of the way to its flight direction each tick.
        facing = if (trident) facing.mul(0.8).add(movement.normalize().mul(0.2)) else movement

        // move the entity
        entity.teleport(nextPos.withDirection(facing))
    }

    private fun expire() {
        isActive = false
        entity.remove()
    }

    internal fun discard() {
        isActive = false
        entity.remove()
    }

    private fun detonate(pos: Pos) {
        if (bypassDamageImmunity) {
            Explosion.bypassingDamageImmunity(
                instance = instance,
                pos = pos,
                radius = explosionRadius,
                fire = explosionFire,
                damage = explosionDamage,
                source = source,
                weapon = weapon,
                ammoType = ammoType,
            )
        } else {
            Explosion(
                instance = instance,
                pos = pos,
                radius = explosionRadius,
                fire = explosionFire,
                damage = explosionDamage,
                source = source,
                weapon = weapon,
                ammoType = ammoType,
            )
        }
        isActive = false
        entity.remove()
    }

    companion object {
        private const val ARROW_DRAG = 0.99
        private const val ARROW_WATER_DRAG = 0.6
        private const val MAX_ARROW_MARGIN = 0.3

        /** What a trident keeps of its speed after hitting an entity: turned around, halved, then nearly stopped. */
        private val TRIDENT_BOUNCE = Vec(-0.01, -0.1, -0.01)

        /** Vanilla's 60 seconds. ponytail: a stuck arrow stays put if its block is broken. */
        private const val STUCK_ARROW_TICKS = 1_200

        val activeProjectiles: MutableList<Projectile> = mutableListOf()

        /** Removes projectile displays during module teardown without detonating them. */
        internal fun shutdown() {
            activeProjectiles.toList().forEach(Projectile::discard)
            activeProjectiles.clear()
        }

        /** A thrown projectile that passes through [ignoredEntities] and reports its landing to [onImpact]. */
        internal fun ignoring(
            instance: Instance,
            pos: Pos,
            model: String,
            direction: Vec,
            speed: Double,
            gravity: Double,
            weapon: Component?,
            ignoredEntities: Set<Entity>,
            catchesFire: Boolean,
            onImpact: (LivingEntity?, Point, Boolean, Entity?) -> Unit,
        ): Projectile =
            Projectile(
                instance,
                pos,
                model,
                direction,
                speed,
                4,
                .33,
                gravity,
                20f,
                null,
                weapon,
                null,
                null,
                1.0,
                96,
                null,
                false,
                ignoredEntities,
                catchesFire,
                onImpact,
            )

        internal fun bypassingDamageImmunity(
            instance: Instance,
            pos: Pos,
            model: String,
            direction: Vec,
            speed: Double,
            explosionRadius: Int,
            explosionFire: Double,
            explosionDamage: Float,
            source: Player?,
            weapon: Component?,
            ignoredEntities: Set<Entity>,
            ammoType: AmmoTypes?,
            trailParticle: Particle? = null,
            trailSpacing: Double = 1.0,
            trailMaxParticles: Int = 96,
            maxRange: Double? = null,
            siege: SiegeImpact? = null,
            gravity: Double = 0.05,
        ): Projectile =
            Projectile(
                instance,
                pos,
                model,
                direction,
                speed,
                explosionRadius,
                explosionFire,
                gravity,
                explosionDamage,
                source,
                weapon,
                ammoType,
                trailParticle,
                trailSpacing,
                trailMaxParticles,
                maxRange,
                true,
                ignoredEntities,
                false,
                null,
                siege = siege,
            )
    }
}

/**
 * Whether a projectile is alight after flying along [ray]. Lava, a lit campfire and the block above a lit
 * campfire light it; water puts it out.
 */
private fun burningAfter(
    ray: Ray,
    instance: Instance,
    burning: Boolean,
): Boolean {
    var result = burning
    ray.firstAlongCells<Unit> { cell ->
        // The iterator also visits cells next to the path.
        if (instance.isChunkLoaded(cell) && ray.hitBox(cell, cell.add(1.0, 1.0, 1.0), Unit) != null) {
            val block = instance.getBlock(cell)
            if (isWater(block)) {
                result = false
            } else if (block.compare(Block.LAVA) || isLitCampfire(block) || isLitCampfire(instance.getBlock(cell.sub(0.0, 1.0, 0.0)))) {
                result = true
            }
        }
        null
    }
    return result
}

private fun isWater(block: Block): Boolean =
    block.compare(Block.WATER) || block.compare(Block.BUBBLE_COLUMN) || block.getProperty("waterlogged") == "true"

private fun isLitCampfire(block: Block): Boolean =
    (block.compare(Block.CAMPFIRE) || block.compare(Block.SOUL_CAMPFIRE)) && block.getProperty("lit") == "true"

internal data class ProjectileImpact(
    val t: Double,
    val point: Point,
    val entity: LivingEntity? = null,
    /** The body of the vehicle that was hit. */
    val vehicle: Entity? = null,
)

internal fun firstProjectileImpact(
    ray: Ray,
    instance: Instance,
    ignoredEntities: Set<Entity> = emptySet(),
    entityMargin: Double = 0.0,
): ProjectileImpact? {
    val blockHit = ray.firstBlock(instance)
    val entityHit =
        ray.firstEntity(
            instance.entities
                .filterIsInstance<LivingEntity>()
                .filter { !it.isDead && it !in ignoredEntities },
            entityMargin,
        )
    val vehicleHit = firstVehicleImpact(ray, instance, ignoredEntities)
    return selectProjectileImpact(blockHit, entityHit, vehicleHit)
}

private fun firstVehicleImpact(
    ray: Ray,
    instance: Instance,
    ignoredEntities: Set<Entity>,
): ProjectileImpact? {
    var closest: ProjectileImpact? = null

    for (runtime in VehicleRegistry.all()) {
        val entity = runtime.entity
        val vehicle = runtime.vehicle
        if (entity.instance !== instance || entity in ignoredEntities) continue

        val position = entity.position
        val t =
            vehicle.hitbox.firstIntersection(
                ray.origin,
                ray.vector,
                position,
                position.yaw,
                position.pitch,
                vehicle.hitboxRoll(entity),
            ) ?: continue

        if (closest == null || t < closest.t) {
            closest = ProjectileImpact(t, ray.origin.add(ray.direction.mul(t)), vehicle = entity)
        }
    }

    return closest
}

internal fun selectProjectileImpact(
    blockHit: Ray.Hit<Block>?,
    entityHit: Ray.Hit<LivingEntity>?,
    vehicleHit: ProjectileImpact? = null,
): ProjectileImpact? =
    listOfNotNull(
        blockHit?.let { ProjectileImpact(it.t, it.point) },
        entityHit?.let { ProjectileImpact(it.t, it.point, it.obj) },
        vehicleHit,
    ).minByOrNull { it.t }
