package net.aechronis.server.weapons

import net.aechronis.combat.Combat
import net.aechronis.combat.objects.Item
import net.aechronis.combat.objects.Melee
import net.aechronis.combat.utils.Mounts
import net.aechronis.combat.utils.Ray
import net.aechronis.horses.managers.Horses
import net.kyori.adventure.sound.Sound
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minestom.server.component.DataComponents
import net.minestom.server.coordinate.Pos
import net.minestom.server.coordinate.Vec
import net.minestom.server.entity.Entity
import net.minestom.server.entity.EntityType
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.CustomModelData
import net.minestom.server.item.component.SwingAnimation
import net.minestom.server.sound.SoundEvent
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** A speed reading above this share of the recent highest is taken for unevenness, not slowing down. */
private const val STEADY_MIN_SHARE = 0.8

/** Before armor, at full charge and [FULL_SPEED]. */
internal const val CHARGE_DAMAGE = 27.0
internal const val FULL_CHARGE_TICKS = 120

/** Blocks per second for full damage: a Thoroughbred's gallop. */
private const val FULL_SPEED = 15.0

/** Slower than this, by stopping or hitting a wall, the charge is lost. Turning keeps it. */
private const val MIN_SPEED = 4.0

/** Below this share of a full charge a left click is only an ordinary, weak hit. */
private const val MIN_POWER = 0.15

// The lance hits whoever is in a lane straight ahead of the horse, whatever the rider's pitch.
private const val LANCE_REACH = 5.0
private const val LANE_HALF_WIDTH = 0.5
private const val LANE_BELOW = 1.0
private const val LANE_ABOVE = 3.0

// The lance is always shown lowered, so the client's own stab, which would swing it out of place, is off.
private val NO_SWING = SwingAnimation(SwingAnimation.Type.NONE, 10)

/** The custom model data of items/lance.json that shows the lance pushed forward by a click. */
private const val THRUST_FRAME = 6F
private const val THRUST_TICKS = 4L

/** Swings this close together come from one click: hitting someone sends both an attack and a swing. */
private const val SAME_CLICK_TICKS = 1L

/** How long a missed click keeps the lance from striking, so that clicking blindly does not pay. */
private const val MISS_TICKS = 20L

/** How long the shield beside a lance stays locked, renewed well before that ends. */
private const val SHIELD_LOCK_MILLIS = 500L
private const val SHIELD_LOCK_TICKS = 5L

// Clients often send two moves on one tick and none on the next, so this spans an even number of ticks.
private const val SPEED_SAMPLE_TICKS = 10
internal const val METER_TICKS = 2
internal const val METER_SEGMENTS = 20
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
                ability("Gallop with it in your main hand to charge"),
                ability("Left click to strike with the charge"),
                ability("Up to 27 damage from 6s of charge and top speed"),
                ability("Hits one target ahead of you per click"),
                ability("A missed click locks the lance for 1s"),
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
        // Not a kinetic weapon like vanilla's spears: while one is used with right click, the client drops left clicks.
        override fun toItemStack(): ItemStack =
            super
                .toItemStack()
                .withMaxStackSize(1)
                .with(DataComponents.ATTACK_ANIMATION, NO_SWING)
    }

private class Charge {
    var ticks = 0
    var speed = 0.0

    /** Until which of the rider's ticks a drop costs no speed. */
    var droppingUntil = 0L
    val positions = ArrayDeque<Pos>()
    val speeds = ArrayDeque<Double>()

    /** On which of the rider's ticks they last swung. */
    var swungAt = Long.MIN_VALUE / 2

    /** Until which of the rider's ticks the lance is shown pushed forward. */
    var thrustUntil = 0L

    /** Until which of the rider's ticks a missed click keeps the lance from striking. */
    var lockedUntil = 0L

    /** Until which of the rider's ticks a click cannot miss, as whoever they just struck is still protected. */
    var forgivenUntil = 0L

    /** Until which of the rider's ticks the lance passes someone by. */
    val passing = WeakHashMap<Entity, Long>()
}

private val charges = WeakHashMap<Player, Charge>()

/** Share of [CHARGE_DAMAGE] dealt after charging for [ticks] at [speed] blocks per second. */
internal fun lancePower(
    ticks: Int,
    speed: Double,
): Double = (ticks.toDouble() / FULL_CHARGE_TICKS).coerceIn(0.0, 1.0) * (speed / FULL_SPEED).coerceIn(0.0, 1.0)

/**
 * The highest of the last few readings, this one included: moves arrive unevenly even on a straight gallop, which would
 * make the meter flicker. A reading far below that is a real slowdown and counts at once. Keeps [recent] up to date.
 */
internal fun steadySpeed(
    recent: ArrayDeque<Double>,
    measured: Double,
): Double {
    recent.addLast(measured)
    if (recent.size > SPEED_SAMPLE_TICKS) recent.removeFirst()
    val highest = recent.max()
    return if (measured < highest * STEADY_MIN_SHARE) measured else highest
}

/** The speed a charge counts with: a horse [dropping] off a ledge keeps the speed it had [before]. */
internal fun chargeSpeed(
    measured: Double,
    before: Double,
    dropping: Boolean,
): Double = if (dropping && measured >= before * DROP_MIN_SPEED) maxOf(measured, before) else measured

/** Builds up a rider's charge while they hold the lance. Runs every player tick. */
internal fun chargeLance(player: Player) {
    val horse = Mounts.mount(player)?.takeIf(Horses::isHorse)
    if (horse == null || player.isDead || !isWielding(player)) {
        if (charges.remove(player) != null) player.sendActionBar(Component.empty())
        return
    }
    val charge = charges.getOrPut(player, ::Charge)

    val lastY = charge.positions.lastOrNull()?.y()
    if (lastY != null && horse.position.y() < lastY) charge.droppingUntil = player.aliveTicks + DROP_TICKS
    val raw = groundSpeed(charge.positions, horse.position).coerceAtMost(Horses.topSpeed(horse))
    val measured = steadySpeed(charge.speeds, raw)
    val speed = chargeSpeed(measured, charge.speed, player.aliveTicks < charge.droppingUntil)
    charge.speed = speed
    charge.ticks = if (speed < MIN_SPEED) 0 else charge.ticks + 1
    if (player.aliveTicks % METER_TICKS == 0L) {
        player.sendActionBar(meter(lancePower(charge.ticks, speed), player.aliveTicks < charge.lockedUntil))
    }
}

/** A left click strikes the nearest target ahead of a charging rider. Runs ahead of combat's own, weaker hit. */
internal fun thrustLance(player: Player) {
    val charge = charges[player] ?: return
    val tick = player.aliveTicks
    val clicked = tick - charge.swungAt > SAME_CLICK_TICKS
    charge.swungAt = tick
    if (!clicked || player.isDead || !isWielding(player) || tick < charge.lockedUntil) return
    val horse = Mounts.mount(player)?.takeIf(Horses::isHorse) ?: return
    charge.thrustUntil = tick + THRUST_TICKS
    val power = lancePower(charge.ticks, charge.speed)
    if (power < MIN_POWER) return

    val forward = forward(player)
    // Someone who cannot be hurt, such as an ally, does not use up the click: it goes to whoever is behind them.
    while (true) {
        val target = target(player, horse, forward, charge) ?: break
        if (strike(player, target, forward, power, charge)) {
            charge.forgivenUntil = tick + HIT_TICKS
            return
        }
    }
    if (tick >= charge.forgivenUntil) charge.lockedUntil = tick + MISS_TICKS
}

/** Whether the lance met [target], hurting them or stopped by their shield. If not, they are passed by for a while. */
private fun strike(
    player: Player,
    target: LivingEntity,
    forward: Vec,
    power: Double,
    charge: Charge,
): Boolean {
    val now = System.currentTimeMillis()
    val hurt = Combat.strike(player, target, lance, (CHARGE_DAMAGE * power).toFloat(), forward)
    if (hurt) {
        charge.passing[target] = player.aliveTicks + HIT_TICKS
        if (target is Player) Horses.dismount(target)
    } else if (target is Player && blockedSince(target, now)) {
        charge.ticks = 0
        charge.passing[target] = player.aliveTicks + BLOCKED_TICKS
    } else {
        // Someone still protected by their last hit can be tried again with the next click.
        charge.passing[target] = player.aliveTicks + if (Combat.canDamage(target, now)) REFUSED_TICKS else 1L
        return false
    }
    player.instance?.playSound(Sound.sound(SoundEvent.ITEM_SPEAR_HIT, Sound.Source.PLAYER, 1F, 1F), target.position)
    return true
}

/** Moves an off hand lance into the inventory, so it is never carried beside another weapon. Runs every player tick. */
internal fun unequipOffHandLance(player: Player) {
    val held = player.itemInOffHand
    if (Item.getFromItemStack(held) !== lance) return
    // With a full inventory it stays there, where it cannot charge.
    if (player.inventory.addItemStack(held)) player.itemInOffHand = ItemStack.AIR
}

/**
 * Keeps an off hand shield down while the lance is in the main hand: right click would raise it, and the client
 * then drops left clicks. Runs every player tick.
 */
internal fun lockLanceShield(player: Player) {
    if (Item.getFromItemStack(player.itemInMainHand) !== lance) return
    if (Item.getFromItemStack(player.itemInOffHand) !== roundShield) return
    if (player.isUsingItem || player.aliveTicks % SHIELD_LOCK_TICKS == 0L) disableShield(player, SHIELD_LOCK_MILLIS)
}

/** Shows a clicked lance pushed forward. Runs every player tick, after [chargeLance]. */
internal fun poseLance(player: Player) {
    val held = player.itemInMainHand
    if (Item.getFromItemStack(held) !== lance) return
    val thrusting = player.aliveTicks < (charges[player]?.thrustUntil ?: 0L)
    if (thrusting == held.has(DataComponents.CUSTOM_MODEL_DATA)) return
    player.itemInMainHand =
        if (thrusting) {
            held.with(
                DataComponents.CUSTOM_MODEL_DATA,
                CustomModelData(listOf(THRUST_FRAME), emptyList(), emptyList(), emptyList()),
            )
        } else {
            held.without(DataComponents.CUSTOM_MODEL_DATA)
        }
}

/** Older lances couch on right click, which drops left clicks, or play the client's stab, which swings a lowered lance out of place. */
internal fun updateLance(player: Player) {
    val held = player.itemInMainHand
    if (Item.getFromItemStack(held) !== lance) return
    if (!held.has(DataComponents.KINETIC_WEAPON) && held.get(DataComponents.ATTACK_ANIMATION) == NO_SWING) return
    player.itemInMainHand =
        held
            .without(DataComponents.KINETIC_WEAPON)
            .with(DataComponents.ATTACK_ANIMATION, NO_SWING)
            .withLore(lance.itemLore)
}

/** Only in the main hand, as a hit gets the bonuses of the weapon held there, and not while holding up a shield. */
private fun isWielding(player: Player): Boolean = !player.isUsingItem && Item.getFromItemStack(player.itemInMainHand) === lance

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

/** The lance's momentum out of 100, bronze to gold. Gray until enough to hit, and while [locked]. */
private fun meter(
    power: Double,
    locked: Boolean,
): Component {
    val armed = power >= MIN_POWER && !locked
    val color = if (armed) METER_END else NamedTextColor.GRAY
    return meterBar(power.toFloat(), armed)
        .append(Component.text(" ${(power * 100).roundToInt()}", color, TextDecoration.BOLD))
        .build()
}

/** A bar of blocks between brackets, turning all gold once full. */
internal fun meterBar(
    progress: Float,
    lit: Boolean,
): TextComponent.Builder {
    val edge = if (lit && progress >= 1F) METER_END else METER_EMPTY
    val bar = Component.text().append(Component.text("❰ ", edge))
    repeat(METER_SEGMENTS) { segment ->
        val full =
            when {
                !lit -> NamedTextColor.GRAY
                progress >= 1F -> METER_END
                else -> TextColor.lerp(segment / (METER_SEGMENTS - 1F), METER_START, METER_END)
            }
        // The block being filled fades in, so the bar grows smoothly.
        val fill = (progress * METER_SEGMENTS - segment).coerceIn(0F, 1F)
        bar.append(Component.text("▮", TextColor.lerp(fill, METER_EMPTY, full)))
    }
    return bar.append(Component.text(" ❱", edge))
}
