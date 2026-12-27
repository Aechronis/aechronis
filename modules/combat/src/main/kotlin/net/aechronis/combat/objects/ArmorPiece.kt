package net.aechronis.combat.objects

import net.aechronis.combat.constants.Tags
import net.kyori.adventure.text.Component
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.EquipmentSlotGroup
import net.minestom.server.entity.Player
import net.minestom.server.entity.attribute.Attribute
import net.minestom.server.entity.attribute.AttributeModifier
import net.minestom.server.entity.attribute.AttributeOperation
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.AttributeList
import net.minestom.server.item.component.Equippable

open class ArmorPiece(
    name: String,
    itemName: Component,
    itemLore: List<Component> = emptyList(),
    itemModel: String = "${Tags.NAMESPACE}:$name",
    val slot: EquipmentSlot,
    val protection: Float,
    enchants: EnchantLevels = emptyMap(),
    val assetId: String? = "${Tags.NAMESPACE}:$name",
    material: Material = Material.WARPED_FUNGUS_ON_A_STICK,
    /** Non-null switches this piece to vanilla armor math: [protection] * 20 armor points plus this toughness. */
    val toughness: Float? = null,
    speed: Float = 0F,
    /** Share of knockback this piece cancels; vanilla netherite is 0.1. */
    knockbackResistance: Double = 0.0,
) : Item(
        name,
        itemName,
        itemLore,
        itemModel,
        material,
        enchants,
    ) {
    private val armorSlotGroup =
        when (slot) {
            EquipmentSlot.HELMET -> EquipmentSlotGroup.HEAD
            EquipmentSlot.CHESTPLATE -> EquipmentSlotGroup.CHEST
            EquipmentSlot.LEGGINGS -> EquipmentSlotGroup.LEGS
            EquipmentSlot.BOOTS -> EquipmentSlotGroup.FEET
            else -> error("Armor pieces must use an armor equipment slot")
        }

    private val attributeModifiers =
        AttributeList(
            listOfNotNull(
                modifier(Attribute.ARMOR, "armor", (protection * 20F).toDouble(), AttributeOperation.ADD_VALUE),
                toughness?.takeIf { it > 0F }?.let {
                    modifier(Attribute.ARMOR_TOUGHNESS, "toughness", it.toDouble(), AttributeOperation.ADD_VALUE)
                },
                speed.takeIf { it != 0F }?.let {
                    modifier(Attribute.MOVEMENT_SPEED, "speed", it.toDouble(), AttributeOperation.ADD_MULTIPLIED_BASE)
                },
                knockbackResistance.takeIf { it != 0.0 }?.let {
                    modifier(Attribute.KNOCKBACK_RESISTANCE, "knockback-resistance", it, AttributeOperation.ADD_VALUE)
                },
            ),
        )

    private fun modifier(
        attribute: Attribute,
        suffix: String,
        amount: Double,
        operation: AttributeOperation,
    ) = AttributeList.Modifier(
        attribute,
        AttributeModifier("${Tags.NAMESPACE}:$name-$suffix", amount, operation),
        armorSlotGroup,
    )

    private val equippable =
        Equippable(
            slot,
            Equippable.DEFAULT_EQUIP_SOUND,
            assetId,
            null,
            null,
            true,
            true,
            false,
            true,
            false,
            Equippable.DEFAULT_SHEARING_SOUND,
        )

    override fun toItemStack(): ItemStack =
        super
            .toItemStack()
            .with(DataComponents.ATTRIBUTE_MODIFIERS, attributeModifiers)
            .with(DataComponents.EQUIPPABLE, equippable)

    companion object {
        private val armorSlots =
            listOf(EquipmentSlot.HELMET, EquipmentSlot.CHESTPLATE, EquipmentSlot.LEGGINGS, EquipmentSlot.BOOTS)

        fun getWorn(player: Player): List<ArmorPiece> = armorSlots.mapNotNull { getFromItemStack(player.getEquipment(it)) as? ArmorPiece }

        /** Damage left after worn armor. [bypassesArmor] only skips vanilla-math pieces; flat pieces always apply. */
        fun reduceDamage(
            player: Player,
            damage: Float,
            bypassesArmor: Boolean,
        ): Float {
            val (vanilla, flat) = getWorn(player).partition { it.toughness != null }
            val flatDamage = damage * (1 - flat.sumOf { it.protection.toDouble() }.toFloat()).coerceIn(0F, 1F)
            if (bypassesArmor || vanilla.isEmpty()) return flatDamage

            val armor = vanilla.sumOf { it.protection * 20.0 }.toFloat()
            val toughness = vanilla.sumOf { it.toughness!!.toDouble() }.toFloat()
            val effective = maxOf(armor / 5F, armor - flatDamage / (2F + toughness / 4F)).coerceAtMost(20F)
            return flatDamage * (1F - effective / 25F)
        }
    }
}
