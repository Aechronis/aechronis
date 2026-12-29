package net.aechronis.server.weapons

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.utils.Mounts
import net.aechronis.combat.utils.Ray
import net.aechronis.horses.managers.Horses
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.KineticWeapon
import net.minestom.server.sound.SoundEvent
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Before armor, at full charge and [FULL_SPEED]. */
private const val CHARGE_DAMAGE = 35.0
private const val FULL_CHARGE_TICKS = 60

/** Blocks per second for full damage: a Thoroughbred's gallop. */
private const val FULL_SPEED = 15.0

/** Slower than this, by stopping or hitting a wall, the charge is lost. Turning keeps it. */
private const val MIN_SPEED = 4.0

/** Below this share of a full charge the lance does not hit by itself. */
private const val MIN_POWER = 0.15

// The lance hits whoever is in a lane straight ahead of the horse, whatever the rider's pitch.
private const val LANCE_REACH = 4.5
private const val LANE_HALF_WIDTH = 0.5
private const val LANE_BELOW = 1.0
private const val LANE_ABOVE = 3.0

/** How long the client keeps the lance couched: vanilla's longest item use. */
private const val COUCH_TICKS = 72_000

// Clients often send two moves on one tick and none on the next, so this spans an even number of ticks.
private const val SPEED_SAMPLE_TICKS = 10
internal const val METER_TICKS = 2
internal const val METER_SEGMENTS = 12
internal val METER_EMPTY = TextColor.color(0x3A3A3A)
internal val METER_START = TextColor.color(0x9C5A2B)
internal val METER_END = TextColor.color(0xFFD75E)

/** A falling horse slows down in the air. From a drop until this long after it, that costs the charge nothing. */
private const val DROP_TICKS = SPEED_SAMPLE_TICKS + 4L

/** Below this share of the speed before the drop, the horse did not just fall but was stopped, as by a wall. */
private const val DROP_MIN_SPEED = 0.5

/** How long before the lance hits the same target again: as long as a hit protects from the next one. */
private const val HIT_TICKS = 10L

/** How long the lance passes someone who blocked it, while it charges again. */
private const val BLOCKED_TICKS = 60L

/** How long someone who could not be hurt, such as an ally, is ridden past before trying again. */
private const val REFUSED_TICKS = 20L

// DURABILITY: undecided, unbreakable for now.
internal val lance: Melee =
    object : Melee(
        name = "lance",
        itemName = title("Lance"),
        itemLore =
            listOf(
                ability("Hold right click on a galloping horse to charge"),
                ability("Up to 35 damage from 3s of charge and top speed"),
                ability("Hits whoever you ride into, again and again"),
                ability("Charged hits dismount riders"),
                ability("Loses its charge when blocked by a shield"),
                ability("Cannot be held in the off hand"),
            ),
        itemModel = model("lance"),
        // Weak on purpose: it is meant to be charged with.
        damage = 2.6,
        attackSpeed = 1 / 1.5,
        knockback = 0.8,
    ) {
        // Only the client uses this, to couch the lance while right click is held; the hit is made here.
        override fun toItemStack(): ItemStack {
            val whole = KineticWeapon.Condition(COUCH_TICKS, 0F, 0F)
            return super
                .toItemStack()
                .withMaxStackSize(1)
                .with(DataComponents.KINETIC_WEAPON, KineticWeapon(10, 10, whole, whole, whole, 0.38F, 1F, null, null))
        }
    }

private class Charge {
    var ticks = 0
    var speed = 0.0

    /** Until which of the rider's ticks a drop costs no speed. */
    var droppingUntil = 0L
    val positions = ArrayDeque<Pos>()

    /** Until which of the rider's ticks the lance passes someone by. */
    val passing = WeakHashMap<Entity, Long>()
}

private val charges = WeakHashMap<Player, Charge>()

/** Share of [CHARGE_DAMAGE] dealt after holding for [ticks] at [speed] blocks per second. */
internal fun lancePower(
    ticks: Int,
    speed: Double,
): Double = (ticks.toDouble() / FULL_CHARGE_TICKS).coerceIn(0.0, 1.0) * (speed / FULL_SPEED).coerceIn(0.0, 1.0)

/** The speed a charge counts with: a horse [dropping] off a ledge keeps the speed it had [before]. */
internal fun chargeSpeed(
    measured: Double,
    before: Double,
    dropping: Boolean,
): Double = if (dropping && measured >= before * DROP_MIN_SPEED) maxOf(measured, before) else measured

/** Builds up a rider's charge while they hold right click, and strikes whoever they ride into. Runs every player tick. */
internal fun chargeLance(player: Player) {
    val horse = Mounts.mount(player)?.takeIf(Horses::isHorse)
    if (horse == null || player.isDead || !isCouching(player)) {
        if (charges.remove(player) != null) player.sendActionBar(Component.empty())
        return
    }

    val charge = charges.getOrPut(player, ::Charge)
    val forward = forward(player)
    val lastY = charge.positions.lastOrNull()?.y()
    if (lastY != null && horse.position.y() < lastY) charge.droppingUntil = player.aliveTicks + DROP_TICKS
    val measured = groundSpeed(charge.positions, horse.position).coerceAtMost(Horses.topSpeed(horse))
    val speed = chargeSpeed(measured, charge.speed, player.aliveTicks < charge.droppingUntil)
    charge.speed = speed
    charge.ticks = if (speed < MIN_SPEED) 0 else charge.ticks + 1
    val power = lancePower(charge.ticks, speed)
    if (player.aliveTicks % METER_TICKS == 0L) player.sendActionBar(meter(power))
    if (power < MIN_POWER) return

    val target = target(player, horse, forward, charge) ?: return
    val now = System.currentTimeMillis()
    val hurt = Combat.strike(player, target, lance, (CHARGE_DAMAGE * power).toFloat(), forward)
    if (hurt) {
        charge.passing[target] = player.aliveTicks + HIT_TICKS
        if (target is Player) Horses.dismount(target)
    } else if (target is Player && blockedSince(target, now)) {
        charge.ticks = 0
        charge.passing[target] = player.aliveTicks + BLOCKED_TICKS
    } else {
        // Someone still protected by their last hit is tried again as soon as that ends.
        if (Combat.canDamage(target, now)) charge.passing[target] = player.aliveTicks + REFUSED_TICKS
        return
    }
    player.instance?.playSound(Sound.sound(SoundEvent.ITEM_SPEAR_HIT, Sound.Source.PLAYER, 1F, 1F), target.position)
}

/** Moves an off hand lance into the inventory, so it is never carried beside another weapon. Runs every player tick. */
internal fun unequipOffHandLance(player: Player) {
    val held = player.itemInOffHand
    if (Item.getFromItemStack(held) !== lance) return
    // With a full inventory it stays there, where it cannot charge.
    if (player.inventory.addItemStack(held)) player.itemInOffHand = ItemStack.AIR
}

/** Only in the main hand: a hit gets the bonuses of the weapon held there. */
private fun isCouching(player: Player): Boolean =
    player.isUsingItem && player.itemUseHand == PlayerHand.MAIN && Item.getFromItemStack(player.itemInMainHand) === lance

private fun forward(player: Player): Vec {
    val yaw = Math.toRadians(player.position.yaw().toDouble())
    return Vec(-sin(yaw), 0.0, cos(yaw))
}

/**
 * Blocks per second over the ground, averaged over a few ticks because clients' moves arrive unevenly.
 * Measured along the path ridden, so turning costs no speed.
 */
private fun groundSpeed(
    positions: ArrayDeque<Pos>,
    now: Pos,
): Double {
    positions.addLast(now)
    if (positions.size > SPEED_SAMPLE_TICKS + 1) positions.removeFirst()
    if (positions.size < 2) return 0.0
    val ridden = positions.zipWithNext { from, to -> hypot(to.x() - from.x(), to.z() - from.z()) }.sum()
    return ridden / (positions.size - 1) * 20.0
}

/** The nearest living thing in the lane ahead that the rider can see. */
private fun target(
    player: Player,
    horse: LivingEntity,
    forward: Vec,
    charge: Charge,
): LivingEntity? {
    val instance = player.instance ?: return null
    return instance
        .getNearbyEntities(horse.position, LANCE_REACH + 2.0)
        .asSequence()
        .filterIsInstance<LivingEntity>()
        .filter { canStrike(player, it) && (charge.passing[it] ?: 0L) <= player.aliveTicks }
        .mapNotNull { entity -> laneDistance(horse.position, forward, entity)?.let { entity to it } }
        .sortedBy { it.second }
        .map { it.first }
        .firstOrNull { entity ->
            val eye = player.position.add(0.0, player.eyeHeight, 0.0)
            val middle = entity.position.add(0.0, entity.boundingBox.height() / 2.0, 0.0)
            Ray(eye, middle.sub(eye).asVec()).firstBlock(instance) == null
        }
}

private fun canStrike(
    rider: Player,
    entity: LivingEntity,
): Boolean =
    entity !== rider &&
        !entity.isDead &&
        // An enemy's horse never takes the hit meant for its rider, nor a parked one the hit meant for a player.
        entity.entityType != EntityType.HORSE &&
        entity.entityType != EntityType.ARMOR_STAND &&
        (entity as? Player)?.gameMode.let { it != GameMode.SPECTATOR && it != GameMode.CREATIVE }

/** How far ahead of [origin] the near side of [entity] is, or null when it is outside the lance's lane. */
private fun laneDistance(
    origin: Pos,
    forward: Vec,
    entity: Entity,
): Double? {
    val x = entity.position.x() - origin.x()
    val z = entity.position.z() - origin.z()
    val ahead = x * forward.x() + z * forward.z()
    val aside = abs(x * forward.z() - z * forward.x())
    val half = entity.boundingBox.width() / 2.0
    val below = entity.position.y() + entity.boundingBox.height() < origin.y() - LANE_BELOW
    val above = entity.position.y() > origin.y() + LANE_ABOVE
    if (ahead < 0.0 || ahead - half > LANCE_REACH || aside > LANE_HALF_WIDTH + half || below || above) return null
    return hypot(ahead - half, aside)
}

/** A lance filling from the grip up, bronze to gold. Its tip lights once it is charged enough to hit. */
private fun meter(power: Double): Component {
    val armed = power >= MIN_POWER
    val bar = Component.text()
    repeat(METER_SEGMENTS) { segment ->
        val full =
            if (armed) TextColor.lerp(segment / (METER_SEGMENTS - 1F), METER_START, METER_END) else NamedTextColor.GRAY
        // The segment being filled fades in, so the bar grows smoothly.
        val fill = (power * METER_SEGMENTS - segment).coerceIn(0.0, 1.0).toFloat()
        bar.append(Component.text("■", TextColor.lerp(fill, METER_EMPTY, full)))
    }
    val damage = (CHARGE_DAMAGE * power).roundToInt().toString().padStart(2)
    return bar
        .append(Component.text("▶", if (armed) METER_END else METER_EMPTY))
        .append(Component.text(" $damage", if (armed) METER_END else NamedTextColor.GRAY))
        .build()
}
