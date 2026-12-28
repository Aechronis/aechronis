package net.aechronis.server.items

import net.aechronis.combat.objects.Item
import net.aechronis.combat.utils.Mounts
import net.aechronis.horses.managers.Horses
import net.aechronis.server.weapons.ability
import net.aechronis.server.weapons.model
import net.aechronis.server.weapons.title
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.title.Title
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.Player
import net.minestom.server.entity.PlayerHand
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.event.item.PlayerBeginItemUseEvent
import net.minestom.server.event.item.PlayerFinishItemUseEvent
import net.minestom.server.event.player.PlayerSpawnEvent
import net.minestom.server.item.ItemAnimation
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.Consumable
import net.minestom.server.item.component.UseCooldown
import net.minestom.server.network.packet.server.play.SetCooldownPacket
import net.minestom.server.sound.SoundEvent
import net.minestom.server.tag.Tag

private const val HEAL = 20F
private const val USE_SECONDS = 7F

// The glyphs of the bandage font: the bar as it fills, then its two endings.
private const val FIRST_FRAME = '\uE100'
private const val FILL_STEPS = 70
private const val DONE_FRAME = 71
private const val INTERRUPTED_FRAME = 72
private val barFont = Key.key("aechronis", "bandage")

/** A new bar waits this long, so an ending stays visible while right click is held. */
private const val BAR_DELAY_TICKS = 8L

// BLOCK holds the hand still. items/bandage.json adds the wrapping motion, made by tools/bandage_motion.py.
private val wrap = Consumable(USE_SECONDS, ItemAnimation.BLOCK, SoundEvent.BLOCK_WOOL_HIT, false, emptyList())

// Its own group, so locking bandages does not spread to other items. The client requires a duration above zero.
private const val COOLDOWN_GROUP = "aechronis:bandage"
private val cooldown = UseCooldown(0.05F, COOLDOWN_GROUP)

/** Longer than any lock lasts. */
private const val LOCK_TICKS = 1_000_000
private val locked = Tag.Boolean("bandage-locked").defaultValue(false)

internal val bandage =
    object : Item(
        name = "bandage",
        itemName = title("Bandage"),
        itemLore =
            listOf(
                ability("Hold for 7s: heals 10 hearts"),
                ability("Interrupted by damage"),
                ability("Cannot be used on a horse or at full health"),
            ),
        itemModel = model("bandage"),
    ) {
        override fun toItemStack(): ItemStack =
            super.toItemStack().with(DataComponents.CONSUMABLE, wrap).with(DataComponents.USE_COOLDOWN, cooldown)
    }

/**
 * Keeps bandages on cooldown while they cannot be used. The client starts the animation and sound by itself, and only a
 * cooldown stops it from doing so. Runs every player tick.
 */
internal fun lockBandage(player: Player) {
    val lock = bandageRefusal(player) != null
    if (lock == player.getTag(locked)) return
    player.setTag(locked, lock)
    player.sendPacket(SetCooldownPacket(COOLDOWN_GROUP, if (lock) LOCK_TICKS else 0))
    if (lock) stopBandage(player)
}

/** The client drops its cooldowns when it changes worlds, so the next tick has to lock again. */
internal fun forgetBandageLock(event: PlayerSpawnEvent) = event.player.removeTag(locked)

internal fun refuseBandage(event: PlayerBeginItemUseEvent) {
    if (Item.getFromItemStack(event.itemStack) !== bandage) return
    val refusal = bandageRefusal(event.player) ?: return
    event.isCancelled = true
    event.player.sendActionBar(Component.text(refusal, NamedTextColor.RED))
}

/** Heals a flat amount and uses up one bandage. */
internal fun onBandageUsed(event: PlayerFinishItemUseEvent) {
    if (Item.getFromItemStack(event.itemStack) !== bandage) return
    // Swapping hands does not restart item use, so a quicker item could otherwise finish as a bandage.
    if (event.useDuration < wrap.consumeTicks()) return
    val player = event.player
    // Item use keeps running through the death cam.
    if (player.isDead || isAtFullHealth(player)) return
    player.health += HEAL
    player.setItemInHand(event.hand, event.itemStack.consume(1))
    showBar(player, DONE_FRAME)
}

/** Any damage taken stops a bandage in use; a player still holding right click starts over. */
internal fun interruptBandage(event: EntityDamageEvent) {
    val player = event.entity as? Player ?: return
    if (event.damage.amount > 0F) stopBandage(player)
}

private fun stopBandage(player: Player) {
    val hand = player.itemUseHand ?: return
    if (!isBandaging(player)) return
    player.refreshActiveHand(false, hand == PlayerHand.OFF, false)
    player.clearItemUse()
    showBar(player, INTERRUPTED_FRAME)
}

/** Unrolls a bandage towards a heart that fills up. Runs every player tick. */
internal fun showBandageProgress(player: Player) {
    val used = player.currentItemUseTime
    if (used < BAR_DELAY_TICKS || used % 2 != 0L || !isBandaging(player)) return
    showBar(player, (used * FILL_STEPS / wrap.consumeTicks()).toInt().coerceAtMost(FILL_STEPS))
}

private fun showBar(
    player: Player,
    frame: Int,
) {
    val bar = Component.text(FIRST_FRAME + frame).font(barFont).shadowColor(ShadowColor.none())
    player.showTitle(Title.title(Component.empty(), bar, 0, BAR_DELAY_TICKS.toInt(), 10))
}

/** Why the player cannot use a bandage right now, or null if they can. */
private fun bandageRefusal(player: Player): String? =
    when {
        isOnHorse(player) -> "You cannot use a bandage on a horse."
        isAtFullHealth(player) -> "You are already at full health."
        else -> null
    }

private fun isAtFullHealth(player: Player): Boolean = player.health >= player.getAttributeValue(Attribute.MAX_HEALTH)

private fun isOnHorse(player: Player): Boolean = Horses.isHorse(Mounts.mount(player))

private fun isBandaging(player: Player): Boolean {
    val hand = player.itemUseHand ?: return false
    return !player.isDead && Item.getFromItemStack(player.getItemInHand(hand)) === bandage
}
