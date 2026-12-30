package net.aechronis.server.weapons

import net.aechronis.combat.EnchantConfig
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.objects.Item
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.entity.damage.DamageType
import net.minestom.server.event.entity.EntityDamageEvent
import net.minestom.server.potion.PotionEffect

/**
 * Shares of the hit instead of flat damage, so an enchantment is worth the same on every weapon.
 * A level of Protection on a full set cancels a level of Sharpness or Power, so the unenchanted balance also holds for maxed players.
 */
internal val enchantStrengths =
    EnchantConfig(
        sharpnessPerLevel = 0.0,
        sharpnessBase = 0.0,
        sharpnessSharePerLevel = 0.07,
        powerPerLevel = 0.07,
        powerBase = 0.0,
        protectionPerPoint = 0.017,
    )

/** Every Blood and Iron weapon, one file each. */
internal val weapons: List<Item>
    get() =
        listOf(
            longsword,
            handAxe,
            spear,
            pike,
            lance,
            pernach,
            shestoper,
            swordbreaker,
            bastardSword,
            shortBow,
            longBow,
            javelin,
            roundShield,
        )

/** Scales a melee hit with [weapon], before armor, by the summed [bonus] of every armor piece the target wears. */
internal fun scalePerPiece(
    event: EntityDamageEvent,
    weapon: Item,
    bonus: (ArmorPiece) -> Float,
) {
    val damage = event.damage
    if (damage.type != DamageType.PLAYER_ATTACK) return
    val attacker = damage.attacker as? Player ?: return
    val target = event.entity as? Player ?: return
    if (Item.getFromItemStack(attacker.itemInMainHand) !== weapon) return
    damage.amount *= 1F + ArmorPiece.getWorn(target).map(bonus).sum()
}

/** Adds or removes a movement speed [modifier], only touching the attribute when that changes something. */
internal fun toggleSpeedModifier(
    player: Player,
    modifier: AttributeModifier,
    active: Boolean,
) {
    val speed = player.getAttribute(Attribute.MOVEMENT_SPEED)
    if (speed.modifiers().any { it.id() == modifier.id() } == active) return
    if (active) speed.addModifier(modifier) else speed.removeModifier(modifier)
}

// Strength of vanilla's Slowness II and Speed I, the only levels Blood and Iron gives.
private val slowness = AttributeModifier("minecraft:effect.slowness", -0.3, AttributeOperation.ADD_MULTIPLIED_TOTAL)
private val speed = AttributeModifier("minecraft:effect.speed", 0.2, AttributeOperation.ADD_MULTIPLIED_TOTAL)

/** Minestom's potion effects are only an icon, so this changes the speed. Runs every player tick. */
internal fun applySpeedEffects(player: Player) {
    toggleSpeedModifier(player, slowness, player.hasEffect(PotionEffect.SLOWNESS))
    toggleSpeedModifier(player, speed, player.hasEffect(PotionEffect.SPEED))
}

internal fun model(path: String) = "aechronis:$path"

internal fun line(
    text: String,
    color: NamedTextColor,
): Component = Component.text(text, color).decoration(TextDecoration.ITALIC, false)

/** A tooltip line for something the weapon does beyond its damage. */
internal fun ability(text: String): Component = line("[$text]", NamedTextColor.GOLD)

internal fun title(text: String): Component = line(text, NamedTextColor.GOLD)
