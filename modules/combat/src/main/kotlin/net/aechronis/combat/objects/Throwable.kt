package net.aechronis.combat.objects

import net.aechronis.combat.Combat
import net.aechronis.combat.constants.Tags
import net.aechronis.combat.utils.Enchants
import net.aechronis.combat.utils.Mounts
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.item.ItemAnimation
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.Consumable
import net.minestom.server.item.component.UseCooldown
import net.minestom.server.item.component.UseEffects
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.network.packet.server.play.SetCooldownPacket
import net.minestom.server.sound.SoundEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

// The client only reports letting go of right click while it believes an item is in use.
private val HOLD_TO_THROW_EFFECTS = UseEffects(true, true, 1f)

private const val MAX_AIMED_THROW_TICKS = 200
private const val MIN_DRAW_POWER = 0.1

// Vanilla throws a trident at full strength once it was held this long, and not at all before.
private const val TRIDENT_CHARGE_TICKS = 10

// Vanilla's arrow inaccuracy, per axis.
private const val ARROW_SPREAD = 0.0172275

// Anything longer in one tick was a teleport.
private const val MAX_SHOOTER_MOVEMENT = 10.0
private const val AIMED_THROW_REFINEMENTS = 16

/** An item readied by holding right click and thrown by letting go. */
class Throwable(
    name: String,
    itemName: Component,
    itemLore: List<Component> = emptyList(),
    itemModel: String = "${Tags.NAMESPACE}:$name",
    material: Material = Material.FIREWORK_STAR,
    val throwSpeed: Double = 1.0,
    val gravity: Double = 0.05,
    val projectileModel: String = itemModel,
    /** A throwable with a cooldown stays in hand when thrown instead of being used up. */
    val throwCooldownMillis: Long? = null,
    /** Throws allowed before [throwCooldownMillis] starts; the count then begins again. */
    private val throwsPerCooldown: Int = 1,
    /** How the holder's arms pose while the item is readied. */
    private val useAnimation: ItemAnimation = ItemAnimation.TRIDENT,
    /** Non-null makes this drawn like a bow: it slows the holder, the throw scales with how long it was drawn, and the item is kept. */
    val drawMillis: Long? = null,
    /** Whether riders of living mounts may use it. */
    val mountable: Boolean = false,
    /** Players shoot a real arrow instead of [projectileModel]. */
    internal val vanillaArrow: Boolean = false,
    /** Without [vanillaArrow] this is thrown, flies, bounces off entities and sticks in blocks like a vanilla trident. */
    internal val vanillaFlight: Boolean = vanillaArrow,
    /** Whether flying through lava or over a lit campfire sets it alight. */
    private val catchesFire: Boolean = false,
    /** Stats for swinging it instead of throwing it; null deals no melee damage. */
    val melee: Melee? = null,
    private val throwSound: SoundEvent? = null,
    private val onImpact: (ThrowableImpact) -> Unit,
) : Item(name, itemName, itemLore, itemModel, material) {
    private val cooldownGroup = "${Tags.NAMESPACE}:$name"

    // By uuid and not in the combat state, which a relog clears.
    private val readyAt = ConcurrentHashMap<UUID, Long>()

    /** Throws made since the last cooldown. */
    private val throwCounts = ConcurrentHashMap<UUID, Int>()

    /** The farthest an aimed throw can land on level ground. */
    val maxAimedRange: Double
        get() {
            val tickLimit = throwSpeed * MAX_AIMED_THROW_TICKS
            return if (gravity > 0.0) minOf(throwSpeed * throwSpeed / gravity, tickLimit) else tickLimit
        }

    init {
        require(throwSpeed.isFinite() && throwSpeed > 0.0) { "Throwable throwSpeed must be positive and finite" }
        require(gravity.isFinite() && gravity >= 0.0) { "Throwable gravity must be non-negative and finite" }
        require(throwCooldownMillis == null || throwCooldownMillis > 0) { "Throwable throwCooldownMillis must be positive" }
        require(throwsPerCooldown > 0) { "Throwable throwsPerCooldown must be positive" }
    }

    override fun toItemStack(): ItemStack {
        val itemStack = withHoldToThrow(super.toItemStack()).withMaxStackSize(1)
        return if (melee == null) itemStack else itemStack.with(DataComponents.ATTRIBUTE_MODIFIERS, melee.attributeModifiers())
    }

    internal fun withHoldToThrow(itemStack: ItemStack): ItemStack {
        val holdable =
            itemStack
                .with(DataComponents.CONSUMABLE, Consumable(3600f, useAnimation, null, false, emptyList()))
                .with(DataComponents.USE_EFFECTS, if (drawMillis != null || vanillaFlight) UseEffects.DEFAULT else HOLD_TO_THROW_EFFECTS)
        val cooldown = throwCooldownMillis ?: return holdable
        return holdable.with(DataComponents.USE_COOLDOWN, UseCooldown(cooldown / 1000f, cooldownGroup))
    }

    /** Bows draw only with an arrow in the inventory. The client poses any consumable, so it is taken off without one. */
    internal fun syncBow(player: Player) {
        if (!vanillaArrow) return
        val held = player.itemInMainHand
        val armed = arrowSlot(player) != null
        if (held.has(DataComponents.CONSUMABLE) == armed) return
        player.itemInMainHand = if (armed) withHoldToThrow(held) else held.without(DataComponents.CONSUMABLE)
    }

    /** The first slot holding a plain arrow. */
    private fun arrowSlot(player: Player): Int? =
        (0 until player.inventory.size).firstOrNull {
            val stack = player.inventory.getItemStack(it)
            stack.material() == Material.ARROW && Item.getFromItemStack(stack) == null
        }

    fun hold(player: Player): Boolean {
        // A blocked hotbar scroll interrupts item use on the client, which then starts it again.
        Combat.playerStates[player]?.heldThrowable?.let { return it === this }
        if (isOnCooldown(player)) return false
        if ((!mountable && Mounts.isMounted(player)) || Vehicle.isVehicleOccupant(player)) {
            Mounts.showBlocked(player)
            return false
        }
        if (Item.getFromItemStack(player.itemInMainHand) !== this) return false
        if (vanillaArrow && arrowSlot(player) == null) return false

        val state = Combat.playerStates.getOrCreate(player)
        state.heldThrowable = this
        state.drawnAt = System.currentTimeMillis()
        return true
    }

    fun release(player: Player) {
        val state = Combat.playerStates[player] ?: return
        if (state.heldThrowable !== this) return
        state.clearThrowable()

        // Switching the item while held cannot create or duplicate a throwable.
        if (Item.getFromItemStack(player.itemInMainHand) !== this) return

        if (!mountable && Mounts.isMounted(player)) return
        val heldMillis = System.currentTimeMillis() - state.drawnAt
        if (vanillaFlight && !vanillaArrow && heldTicks(heldMillis) < TRIDENT_CHARGE_TICKS) return
        val power = drawMillis?.let { drawPower(heldMillis, it) } ?: 1.0
        if (power < MIN_DRAW_POWER) return
        if (vanillaArrow) {
            // The arrows may have left the inventory during the draw.
            val slot = arrowSlot(player) ?: return
            val arrows = player.inventory.getItemStack(slot)
            player.inventory.setItemStack(slot, arrows.withAmount(arrows.amount() - 1))
        }
        // read before the arrow flies: the shooter may hold something else when it lands
        val powerMultiplier =
            if (vanillaArrow) Enchants.powerMultiplier(Enchants.level(player.itemInMainHand, Enchantment.POWER)) else 1F
        val cooldown = throwCooldownMillis
        if (cooldown != null) {
            countThrow(player, cooldown)
        } else if (drawMillis == null) {
            consumeOne(player)
        }
        val origin = player.position.add(0.0, player.eyeHeight, 0.0)
        val direction = origin.direction()
        val velocity = direction.mul(throwSpeed * power).let { if (vanillaFlight) arrowLaunch(player, it, throwSpeed * power) else it }
        val instance = player.instance
        if (vanillaArrow) {
            val pitch = 1F / (Random.nextFloat() * 0.4F + 1.2F) + power.toFloat() * 0.5F
            instance.playSound(Sound.sound(SoundEvent.ENTITY_ARROW_SHOOT, Sound.Source.PLAYER, 1F, pitch), player.position)
        }
        throwSound?.let { instance.playSound(Sound.sound(it, Sound.Source.PLAYER, 1F, 1F), player.position) }
        Projectile(
            instance = instance,
            pos = if (vanillaFlight) origin.sub(0.0, 0.1, 0.0) else origin.add(direction.mul(0.35)),
            model = projectileModel,
            direction = velocity.normalize(),
            speed = velocity.length(),
            gravity = gravity,
            source = player,
            weapon = itemName,
            catchesFire = catchesFire,
            vanillaArrow = vanillaArrow,
            vanillaFlight = vanillaFlight,
            criticalArrow = vanillaArrow && power >= 1.0,
            onImpact = { target, point, burning, vehicle ->
                if (vanillaArrow) {
                    val pitch = 1.2F / (Random.nextFloat() * 0.2F + 0.9F)
                    instance.playSound(Sound.sound(SoundEvent.ENTITY_ARROW_HIT, Sound.Source.NEUTRAL, 1F, pitch), point)
                }
                onImpact(
                    ThrowableImpact(
                        this,
                        player,
                        instance,
                        target,
                        point,
                        velocity,
                        power = power.toFloat(),
                        burning = burning,
                        powerMultiplier = powerMultiplier,
                        vehicle = vehicle,
                    ),
                )
            },
        )
    }

    /** Vanilla's launch: random spread, plus the shooter's own movement (vertical only in the air). */
    private fun arrowLaunch(
        player: Player,
        aimed: Vec,
        speed: Double,
    ): Vec {
        fun spread() = ARROW_SPREAD * (Random.nextDouble() - Random.nextDouble()) * speed

        val positions = Combat.playerStates[player]?.previousPositions.orEmpty()
        val moved =
            if (positions.size < 2) Vec.ZERO else positions[positions.size - 1].sub(positions[positions.size - 2]).asVec()
        val carried = if (moved.length() > MAX_SHOOTER_MOVEMENT) Vec.ZERO else moved
        return aimed
            .add(spread(), spread(), spread())
            .add(carried.x(), if (player.isOnGround) 0.0 else carried.y(), carried.z())
    }

    /**
     * Throws from an AI-controlled [thrower] on the low arc reaching [targetPosition], returning
     * false when it is out of reach. Only [validTargets] and their vehicles can be hit.
     */
    fun throwFromEntity(
        thrower: LivingEntity,
        targetPosition: Pos,
        validTargets: Collection<LivingEntity>,
    ): Boolean {
        if (thrower.isDead || thrower.isRemoved) return false
        val instance = thrower.instance ?: return false
        val origin = thrower.position.add(0.0, thrower.eyeHeight, 0.0)
        val direction = aimedThrowDirection(targetPosition.sub(origin).asVec(), throwSpeed, gravity) ?: return false

        val targets = HashSet<Entity>(validTargets)
        validTargets.filterIsInstance<Player>().mapNotNullTo(targets) { VehicleRegistry.ride(it)?.entity }
        val ignored =
            (instance.entities.filterIsInstance<LivingEntity>() + VehicleRegistry.all().map { it.entity })
                .filterNotTo(hashSetOf<Entity>()) { it in targets }

        thrower.swingMainHand()
        Projectile.ignoring(
            instance = instance,
            pos = origin.add(direction.mul(0.35)),
            model = projectileModel,
            direction = direction,
            speed = throwSpeed,
            gravity = gravity,
            weapon = itemName,
            ignoredEntities = ignored,
            catchesFire = catchesFire,
            onImpact = { target, point, burning, vehicle ->
                onImpact(
                    ThrowableImpact(this, thrower, instance, target, point, direction, targets, burning = burning, vehicle = vehicle),
                )
            },
        )
        return true
    }

    fun onHolderDeath(player: Player) {
        stopHolding(player)
    }

    private fun isOnCooldown(player: Player): Boolean {
        return System.currentTimeMillis() < (readyAt[player.uuid] ?: return false)
    }

    private fun countThrow(
        player: Player,
        cooldownMillis: Long,
    ) {
        val thrown = (throwCounts[player.uuid] ?: 0) + 1
        throwCounts[player.uuid] = thrown % throwsPerCooldown
        if (thrown == throwsPerCooldown) startCooldown(player, cooldownMillis)
    }

    private fun startCooldown(
        player: Player,
        cooldownMillis: Long,
    ) {
        readyAt[player.uuid] = System.currentTimeMillis() + cooldownMillis
        showCooldown(player)
    }

    /** Shows what is left of the cooldown; a client that just joined knows nothing of it. */
    internal fun showCooldown(player: Player) {
        val remaining = (readyAt[player.uuid] ?: return) - System.currentTimeMillis()
        if (remaining > 0) player.sendPacket(SetCooldownPacket(cooldownGroup, (remaining / MinecraftServer.TICK_MS).toInt()))
    }

    private fun consumeOne(player: Player) {
        val item = player.itemInMainHand
        player.itemInMainHand =
            if (item.amount() <= 1) {
                ItemStack.AIR
            } else {
                item.withAmount(item.amount() - 1)
            }
    }

    /** Ends a hold the client did not release; a release resets item use itself. */
    private fun stopHolding(player: Player) {
        Combat.playerStates[player]?.clearThrowable()
        player.refreshActiveHand(false, false, false)
        player.clearItemUse()
    }
}

/** Whole ticks like vanilla counts them, so a full draw is never a few ms short. */
private fun heldTicks(heldMillis: Long): Long = (heldMillis + MinecraftServer.TICK_MS / 2) / MinecraftServer.TICK_MS

/** Vanilla's bow charge curve, from 0 to 1. */
internal fun drawPower(
    heldMillis: Long,
    drawMillis: Long,
): Double {
    val drawn = heldTicks(heldMillis) * MinecraftServer.TICK_MS.toDouble() / drawMillis
    return ((drawn * drawn + drawn * 2) / 3).coerceIn(0.0, 1.0)
}

/** The launch direction whose low arc reaches [offset] under per-tick [gravity], or null when out of reach. */
internal fun aimedThrowDirection(
    offset: Vec,
    speed: Double,
    gravity: Double,
): Vec? {
    if (offset.isZero) return null

    // A projectile n ticks after launch has moved n * velocity - gravity * n * (n + 1) / 2.
    fun launchVelocity(ticks: Double) = Vec(offset.x() / ticks, offset.y() / ticks + gravity * (ticks + 1) / 2, offset.z() / ticks)

    val arrival = (1..MAX_AIMED_THROW_TICKS).firstOrNull { launchVelocity(it.toDouble()).length() <= speed } ?: return null
    var tooFast = (arrival - 1).toDouble()
    var reachable = arrival.toDouble()
    repeat(AIMED_THROW_REFINEMENTS) {
        val middle = (tooFast + reachable) / 2
        if (launchVelocity(middle).length() <= speed) reachable = middle else tooFast = middle
    }
    return launchVelocity(reachable).normalize()
}
