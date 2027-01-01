package net.aechronis.horses.objects

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minestom.server.entity.metadata.animal.HorseMeta
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.tag.Tag

/**
 * Breeds with fixed stats and no breeding. Horses without a type keep random stats and can be bred.
 * [jump] is vanilla's jump strength: 0.57 clears 2 blocks, 0.7 clears 3 and 0.82 clears 4.
 */
enum class HorseType(
    val displayName: String,
    val blocksPerSecond: Double,
    val jump: Double,
    val maxHealth: Double,
    val variant: HorseMeta.Variant,
    private val description: String,
) {
    WILD("Wild Horse", 8.0, 0.7, 24.0, HorseMeta.Variant.BROWN, "Roams the grasslands"),
    SHIRE("Shire", 9.5, 0.57, 40.0, HorseMeta.Variant.BLACK, "Sturdy and dependable"),
    ARABIAN("Arabian", 13.0, 0.7, 30.0, HorseMeta.Variant.WHITE, "Fast and agile"),
    THOROUGHBRED("Thoroughbred", 15.0, 0.82, 30.0, HorseMeta.Variant.CHESTNUT, "The fastest horse and best jumper"),
    ;

    /** An egg that places a full-grown horse of this type. */
    fun egg(): ItemStack =
        ItemStack
            .of(Material.HORSE_SPAWN_EGG)
            .withCustomName(line(displayName, NamedTextColor.GOLD))
            .withLore(
                listOf(
                    line(description, NamedTextColor.DARK_AQUA),
                    line("[%.1f blocks/s, %.0f health]".format(blocksPerSecond, maxHealth), NamedTextColor.GOLD),
                    line("[Needs a saddle to ride]", NamedTextColor.GOLD),
                ),
            ).withTag(tag, name)

    companion object {
        private val tag = Tag.String("horses:type")

        fun fromEgg(egg: ItemStack): HorseType? = fromName(egg.getTag(tag))

        fun fromName(name: String?): HorseType? = entries.firstOrNull { it.name == name }

        private fun line(
            text: String,
            color: NamedTextColor,
        ): Component = Component.text(text, color).decoration(TextDecoration.ITALIC, false)
    }
}
