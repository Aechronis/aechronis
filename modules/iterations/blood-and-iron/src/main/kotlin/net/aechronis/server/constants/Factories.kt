package net.aechronis.server.constants

import net.aechronis.horses.objects.HorseType
import net.aechronis.nodes.objects.ActiveBuildingDefinition
import net.aechronis.nodes.objects.ActiveBuildingRecipe
import net.aechronis.server.items.enchantBook
import net.aechronis.server.weapons.title
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.minestom.server.component.DataComponents
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.registry.RegistryKey

/**
 * Factories run by themselves and drop what their town picked on the ground, so enemies can raid them.
 * A higher building tier unlocks stronger picks; the tier of the territory they stand in raises the amount.
 */
object Factories {
    const val DURATION_MS = 6 * 60 * 60_000L

    /** [drops] is what tiers 1, 2 and 3 offer. */
    private fun factory(
        name: String,
        displayName: String,
        beamGlass: Block,
        drops: (tier: Int) -> List<ItemStack>,
    ) = ActiveBuildingDefinition(
        name = name,
        displayName = title(displayName),
        recipes = (1..3).associateWith { tier -> drops(tier).map(::recipe) },
        automatic = true,
        beamGlass = beamGlass,
    )

    private fun recipe(drop: ItemStack): ActiveBuildingRecipe {
        val displayName = checkNotNull(drop.get(DataComponents.CUSTOM_NAME)) { "A factory drop needs a name" }
        return ActiveBuildingRecipe(
            name = PlainTextComponentSerializer.plainText().serialize(displayName),
            displayName = displayName,
            input = emptyList(),
            output = listOf(drop),
        )
    }

    /** Tier N offers levels 1 to N; each level below the tier adds one more book. */
    private fun books(
        name: String,
        displayName: String,
        beamGlass: Block,
        enchantment: RegistryKey<Enchantment>,
        maxLevel: Int,
        uses: Int = 1,
    ) = factory(name, displayName, beamGlass) { tier ->
        (1..minOf(tier, maxLevel)).map { level -> enchantBook(enchantment, level, uses).withAmount(tier - level + 1) }
    }

    val weaponryFactory = books("weaponry-factory", "Weaponry Factory", Block.RED_STAINED_GLASS, Enchantment.SHARPNESS, maxLevel = 3)

    // four charges, one per armor piece, so armor keeps pace with weapons
    val armouryFactory =
        books("armoury-factory", "Armoury Factory", Block.BLUE_STAINED_GLASS, Enchantment.PROTECTION, maxLevel = 3, uses = 4)

    val archeryFactory = books("archery-factory", "Archery Factory", Block.LIME_STAINED_GLASS, Enchantment.POWER, maxLevel = 3)

    val stables =
        factory("stables", "Stables", Block.YELLOW_STAINED_GLASS) { tier ->
            listOf(HorseType.SHIRE, HorseType.ARABIAN, HorseType.THOROUGHBRED)
                .take(tier)
                .mapIndexed { index, type -> type.egg().withAmount(tier - index) }
        }

    // one engine a run wherever it stands
    val siegeFactory =
        factory("siege-factory", "Siege Factory", Block.PURPLE_STAINED_GLASS) { tier ->
            listOf(SiegeEngines.batteringRam, SiegeEngines.ballista, SiegeEngines.catapult).take(tier).map { it.toItemStack() }
        }.copy(territoryBonus = false)

    val list: List<ActiveBuildingDefinition> = listOf(weaponryFactory, armouryFactory, archeryFactory, stables, siegeFactory)
}
