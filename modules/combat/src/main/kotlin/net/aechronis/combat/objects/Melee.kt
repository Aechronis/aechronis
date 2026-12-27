package net.aechronis.combat.objects

import net.aechronis.combat.constants.Tags
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.EquipmentSlotGroup
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.AttributeList
import java.text.DecimalFormat

open class Melee(
    name: String,
    itemName: Component,
    itemLore: List<Component> = emptyList(),
    itemModel: String = "${Tags.NAMESPACE}:$name",
    enchants: EnchantLevels = emptyMap(),
    val damage: Double,
    val attackSpeed: Double = 4.0,
    val knockback: Double = 0.4,
    val sweepable: Boolean = false,
    /** Blocks; vanilla's is 3. */
    val reach: Double = 3.0,
    /** Scales attack damage, before armor, against a player wearing any [ArmorPiece]. */
    val armoredMultiplier: Double = 1.0,
    /** Added to the main hand weapon's damage while this one is held in the off hand. */
    val offHandBonus: Double = 0.0,
    /** Scales critical hits; vanilla's is 1.5. */
    val criticalMultiplier: Double = 1.5,
) : Item(
        name,
        itemName,
        itemLore,
        itemModel,
        enchants = enchants,
    ) {
    internal fun attributeModifiers(): AttributeList {
        val cooldown = DecimalFormat("0.##").format(1.0 / attackSpeed)
        val modifiers =
            mutableListOf(
                AttributeList.Modifier(
                    Attribute.ATTACK_DAMAGE,
                    AttributeModifier(
                        // vanilla's id: the client only adds the player's base value to the tooltip for this one
                        "minecraft:base_attack_damage",
                        damage - 1.0,
                        AttributeOperation.ADD_VALUE,
                    ),
                    EquipmentSlotGroup.MAIN_HAND,
                ),
                AttributeList.Modifier(
                    Attribute.ATTACK_SPEED,
                    AttributeModifier(
                        "minecraft:base_attack_speed",
                        attackSpeed - 4.0,
                        AttributeOperation.ADD_VALUE,
                    ),
                    EquipmentSlotGroup.MAIN_HAND,
                    AttributeList.Display.Override(Component.text(" ${cooldown}s Attack Cooldown", NamedTextColor.DARK_GREEN)),
                ),
            )

        if (reach != 3.0) {
            modifiers +=
                AttributeList.Modifier(
                    Attribute.ENTITY_INTERACTION_RANGE,
                    AttributeModifier("${Tags.NAMESPACE}:reach", reach - 3.0, AttributeOperation.ADD_VALUE),
                    EquipmentSlotGroup.MAIN_HAND,
                )
        }

        return AttributeList(modifiers)
    }

    override fun toItemStack(): ItemStack = super.toItemStack().with(DataComponents.ATTRIBUTE_MODIFIERS, attributeModifiers())

    companion object {
        /** The melee stats [itemStack] hits with: its own, or those of a throwable that can also be swung. */
        fun of(itemStack: ItemStack): Melee? =
            when (val item = Item.getFromItemStack(itemStack)) {
                is Melee -> item
                is Throwable -> item.melee
                else -> null
            }
    }
}
