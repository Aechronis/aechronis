package net.aechronis.server.constants

import net.aechronis.combat.objects.ArmorPiece
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minestom.server.entity.EquipmentSlot
import net.minestom.server.entity.Player

/** Vanilla armor math; points, toughness and speed are per piece. */
object Armor {
    private val lightLore =
        listOf(
            line("Lightweight leather and chain,", NamedTextColor.DARK_AQUA),
            line("allows for precise ranged combat.", NamedTextColor.DARK_AQUA),
            line("[+50% Ranged Damage]", NamedTextColor.GOLD),
        )

    private val mediumLore =
        listOf(
            line("Forged from quality steel,", NamedTextColor.DARK_AQUA),
            line("strikes a perfect balance of swiftness and strength.", NamedTextColor.DARK_AQUA),
        )

    private val heavyLore =
        listOf(
            line("Full suit of thick plate,", NamedTextColor.DARK_AQUA),
            line("sacrifices mobility for superior protection.", NamedTextColor.DARK_AQUA),
            line("[-25% Movement Speed while wearing full set]", NamedTextColor.GOLD),
            line("[-25% Arrow and Javelin Damage Taken while wearing full set]", NamedTextColor.GOLD),
            line("[-50% Bow Damage, -5% Javelin Damage]", NamedTextColor.GOLD),
            line("[Cannot ride horses]", NamedTextColor.GOLD),
        )

    val light: List<ArmorPiece> =
        listOf(
            piece(
                "light-helmet",
                "Light Helmet",
                EquipmentSlot.HELMET,
                points = 1F,
                toughness = 0F,
                lore = lightLore,
            ),
            piece(
                "light-chestplate",
                "Light Chestplate",
                EquipmentSlot.CHESTPLATE,
                points = 2.5F,
                toughness = 0F,
                lore = lightLore,
            ),
            piece(
                "light-leggings",
                "Light Leggings",
                EquipmentSlot.LEGGINGS,
                points = 2F,
                toughness = 0F,
                lore = lightLore,
            ),
            piece(
                "light-boots",
                "Light Boots",
                EquipmentSlot.BOOTS,
                points = 1F,
                toughness = 0F,
                lore = lightLore,
            ),
        )

    val medium: List<ArmorPiece> =
        listOf(
            piece(
                "medium-helmet",
                "Medium Helmet",
                EquipmentSlot.HELMET,
                points = 2F,
                toughness = 0F,
                lore = mediumLore,
            ),
            piece(
                "medium-chestplate",
                "Medium Chestplate",
                EquipmentSlot.CHESTPLATE,
                points = 6F,
                toughness = 0F,
                lore = mediumLore,
            ),
            piece(
                "medium-leggings",
                "Medium Leggings",
                EquipmentSlot.LEGGINGS,
                points = 4F,
                toughness = 0F,
                lore = mediumLore,
            ),
            piece(
                "medium-boots",
                "Medium Boots",
                EquipmentSlot.BOOTS,
                points = 2F,
                toughness = 0F,
                lore = mediumLore,
            ),
        )

    val heavy: List<ArmorPiece> =
        listOf(
            piece(
                "heavy-helmet",
                "Heavy Helmet",
                EquipmentSlot.HELMET,
                points = 2.5F,
                toughness = 0F,
                speed = -0.05F,
                lore = heavyLore,
                knockbackResistance = 0.1,
            ),
            piece(
                "heavy-chestplate",
                "Heavy Chestplate",
                EquipmentSlot.CHESTPLATE,
                points = 7.5F,
                toughness = 0F,
                speed = -0.075F,
                lore = heavyLore,
                knockbackResistance = 0.1,
            ),
            piece(
                "heavy-leggings",
                "Heavy Leggings",
                EquipmentSlot.LEGGINGS,
                points = 5F,
                toughness = 0F,
                speed = -0.075F,
                lore = heavyLore,
                knockbackResistance = 0.1,
            ),
            piece(
                "heavy-boots",
                "Heavy Boots",
                EquipmentSlot.BOOTS,
                points = 2F,
                toughness = 0F,
                speed = -0.05F,
                lore = heavyLore,
                knockbackResistance = 0.1,
            ),
        )

    val all: List<ArmorPiece> = light + medium + heavy

    /** Even one heavy piece keeps a player off horses. */
    fun rideRestriction(player: Player): Component? =
        if (ArmorPiece.getWorn(player).any(heavy::contains)) {
            Component.text("You cannot ride a horse in heavy armor.", NamedTextColor.RED)
        } else {
            null
        }

    private fun line(
        text: String,
        color: NamedTextColor,
    ): Component = Component.text(text, color).decoration(TextDecoration.ITALIC, false)

    private fun piece(
        name: String,
        displayName: String,
        slot: EquipmentSlot,
        points: Float,
        toughness: Float,
        lore: List<Component>,
        speed: Float = 0F,
        knockbackResistance: Double = 0.0,
    ): ArmorPiece =
        ArmorPiece(
            name = name,
            itemName = line(displayName, NamedTextColor.WHITE),
            itemLore = lore,
            slot = slot,
            protection = points / 20F,
            // Helmets render their 3D item model; an equipment asset would hide it.
            assetId = if (slot == EquipmentSlot.HELMET) null else "aechronis:${name.substringBefore('-')}",
            toughness = toughness,
            speed = speed,
            knockbackResistance = knockbackResistance,
        )
}
