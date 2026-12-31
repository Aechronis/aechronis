package net.aechronis.server.weapons

import net.aechronis.combat.Combat
import net.aechronis.combat.managers.CombatTags
import net.aechronis.combat.objects.Item
import net.aechronis.combat.utils.CombatDamageKind
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import net.minestom.server.entity.LivingEntity
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.item.PlayerBeginItemUseEvent
import net.minestom.server.event.player.PlayerDeathEvent
import net.minestom.server.event.player.PlayerTickEvent
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.network.packet.server.play.SetCooldownPacket
import net.minestom.server.tag.Tag
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.sin

private const val SHIELD_HEALTH = 13f
private const val SHIELD_BROKEN_MILLIS = 7_000L
private const val SHIELD_UNEQUIP_MILLIS = 3_000L
private const val SHIELD_RESET_MILLIS = 8_000L

// Combat's damage immunity, which a blocked hit does not start.
private const val SHIELD_IMMUNITY_MILLIS = 500L

// The client's cooldown group for a shield without a use_cooldown component.
private const val SHIELD_COOLDOWN_GROUP = "minecraft:shield"

// DURABILITY: undecided, unbreakable for now.
internal val roundShield =
    Item(
        "roundshield",
        title("Round Shield"),
        itemLore =
            listOf(
                ability("Breaks for 7s after blocking 13 damage"),
                ability("Recovers after 8s without a block"),
                ability("Cannot be used with a Hand Axe or Long Bow"),
            ),
        itemModel = model("roundshield"),
        material = Material.SHIELD,
    )

private class ShieldState(
    var damage: Float = 0f,
    var lastBlockAt: Long = 0L,
    var immuneSince: Long = 0L,
    var immuneDamage: Float = 0f,
    var disabledUntil: Long = 0L,
)

private val states = ConcurrentHashMap<UUID, ShieldState>()

/** A hit's damage before armor, which has already reduced the amount by the time the block is judged. */
private val rawDamage = Tag.Float("blood-and-iron:raw_damage")

private fun isDisabled(player: Player): Boolean = System.currentTimeMillis() < (states[player.uuid]?.disabledUntil ?: 0L)

/** Whether [hand] holds a weapon that cannot be paired with a shield. */
private fun forbidsShield(
    player: Player,
    hand: PlayerHand,
): Boolean {
    val item = Item.getFromItemStack(player.getItemInHand(hand))
    return item === handAxe || item === longBow
}

private fun otherHand(hand: PlayerHand) = if (hand == PlayerHand.MAIN) PlayerHand.OFF else PlayerHand.MAIN

private fun isBlocking(player: Player): Boolean {
    if (!player.isUsingItem) return false
    val hand = player.itemUseHand ?: return false
    return Item.getFromItemStack(player.getItemInHand(hand)) === roundShield &&
        !forbidsShield(player, otherHand(hand)) &&
        !isDisabled(player)
}

// ponytail: judged from where the attacker stands, not the projectile's flight path.
private fun isInFront(
    player: Player,
    attacker: LivingEntity,
): Boolean {
    val yaw = Math.toRadians(player.position.yaw().toDouble())
    val x = attacker.position.x() - player.position.x()
    val z = attacker.position.z() - player.position.z()
    return -sin(yaw) * x + cos(yaw) * z > 0.0
}

/** Whether [player]'s shield has blocked a hit at or after [time], in milliseconds. */
internal fun blockedSince(
    player: Player,
    time: Long,
): Boolean = (states[player.uuid]?.lastBlockAt ?: 0L) >= time

private fun playShieldSound(
    player: Player,
    sound: String,
) {
    player.instance?.playSound(Sound.sound(Key.key(sound), Sound.Source.PLAYER, 1f, 1f), player.position)
}

/** Lowers the shield and keeps it unusable for at least [millis]; never shortens a longer cooldown. */
internal fun disableShield(
    player: Player,
    millis: Long,
) {
    val now = System.currentTimeMillis()
    val state = states.getOrPut(player.uuid) { ShieldState() }
    state.disabledUntil = maxOf(state.disabledUntil, now + millis)
    // Only the shield is lowered; a bow being drawn in the other hand keeps its draw.
    val inUse = player.itemUseHand?.takeIf { player.isUsingItem }?.let(player::getItemInHand)
    if (inUse != null && Item.getFromItemStack(inUse) === roundShield) {
        player.refreshActiveHand(false, false, false)
        player.clearItemUse()
    }
    player.sendPacket(SetCooldownPacket(SHIELD_COOLDOWN_GROUP, ((state.disabledUntil - now) / 50L).toInt()))
}

/** Holding a hand axe or long bow moves an off hand shield into the inventory. Runs every player tick. */
private fun unequipShield(player: Player) {
    if (!forbidsShield(player, PlayerHand.MAIN)) return
    val shield = player.itemInOffHand
    if (Item.getFromItemStack(shield) !== roundShield) return
    // With a full inventory the shield stays in the off hand, where the weapon still keeps it from being raised.
    val moved = player.inventory.addItemStack(shield)
    if (moved) player.itemInOffHand = ItemStack.AIR
    if (moved || !isDisabled(player)) disableShield(player, SHIELD_UNEQUIP_MILLIS)
}

private fun breakShield(player: Player) {
    disableShield(player, SHIELD_BROKEN_MILLIS)
    states[player.uuid]?.damage = 0f
    playShieldSound(player, "item.shield.break")
}

/** Like health, the shield only takes the difference of a harder hit shortly after another one. */
private fun drainShield(
    player: Player,
    damage: Float,
) {
    val now = System.currentTimeMillis()
    val state = states.getOrPut(player.uuid) { ShieldState() }
    if (now - state.lastBlockAt >= SHIELD_RESET_MILLIS) state.damage = 0f
    state.lastBlockAt = now
    if (now - state.immuneSince >= SHIELD_IMMUNITY_MILLIS) {
        state.immuneSince = now
        state.immuneDamage = 0f
    }
    state.damage += (damage - state.immuneDamage).coerceAtLeast(0f)
    state.immuneDamage = maxOf(state.immuneDamage, damage)
    if (state.damage >= SHIELD_HEALTH) breakShield(player) else playShieldSound(player, "item.shield.block")
}

private fun block(event: EntityDamageEvent) {
    val player = event.entity as? Player ?: return
    val kind = Combat.damageKind(event.damage)
    if (kind != CombatDamageKind.MELEE && kind != CombatDamageKind.PROJECTILE) return
    val attacker = event.damage.attacker as? LivingEntity ?: return
    if (!isBlocking(player) || !isInFront(player, attacker)) return

    event.isCancelled = true
    // The tag listener skips cancelled hits, but a blocked one is still combat.
    if (attacker is Player && attacker !== player) CombatTags.tag(attacker, player)
    // An archer may have switched to the hand axe while the arrow was in the air.
    if (kind == CombatDamageKind.MELEE && Item.getFromItemStack(attacker.itemInMainHand) === handAxe) {
        breakShield(player)
    } else {
        drainShield(player, event.damage.getTag(rawDamage) ?: event.damage.amount)
    }
}

/**
 * Two global nodes: one ahead of combat's armor reduction, and one behind every listener that may
 * cancel the damage (friendly fire, respawn protection) but ahead of the duel elimination and combat's low priority ones.
 */
internal val roundShieldNodes: List<EventNode<Event>> =
    listOf(
        EventNode.all("blood-and-iron-shield-raw").setPriority(-1000).apply {
            addListener(EntityDamageEvent::class.java) { it.damage.setTag(rawDamage, it.damage.amount) }
        },
        EventNode.all("blood-and-iron-shield").setPriority(997).apply {
            addListener(EntityDamageEvent::class.java, ::block)
            addListener(PlayerBeginItemUseEvent::class.java) { event ->
                if (Item.getFromItemStack(event.itemStack) !== roundShield) return@addListener
                if (isDisabled(event.player) || forbidsShield(event.player, otherHand(event.hand))) event.isCancelled = true
            }
            addListener(PlayerTickEvent::class.java) { unequipShield(it.player) }
            addListener(PlayerDeathEvent::class.java) { states.remove(it.player.uuid) }
        },
    )
