package net.aechronis.server.constants

import net.aechronis.nodes.objects.ActiveBuildingDefinition
import net.aechronis.nodes.objects.ActiveBuildingRecipe
import net.kyori.adventure.text.Component
import net.minestom.server.MinecraftServer
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class FactoriesTest {
    @BeforeTest
    fun initRegistries() {
        MinecraftServer.init()
    }

    @Test
    fun `higher tiers offer stronger picks and more books`() {
        val offers =
            Factories.list.associate { factory ->
                factory.name to (1..3).map { tier -> factory.recipes.getValue(tier).map { "${it.output.single().amount()} ${it.name}" } }
            }
        assertEquals(
            listOf(
                listOf("1 Sharpness I"),
                listOf("2 Sharpness I", "1 Sharpness II"),
                listOf("3 Sharpness I", "2 Sharpness II", "1 Sharpness III"),
            ),
            offers["weaponry-factory"],
        )
        assertEquals(
            listOf(
                listOf("1 Protection I"),
                listOf("2 Protection I", "1 Protection II"),
                listOf("3 Protection I", "2 Protection II", "1 Protection III"),
            ),
            offers["armoury-factory"],
        )
        assertEquals(
            listOf(listOf("1 Power I"), listOf("2 Power I", "1 Power II"), listOf("3 Power I", "2 Power II", "1 Power III")),
            offers["archery-factory"],
        )
        assertEquals(
            listOf(listOf("1 Shire"), listOf("2 Shire", "1 Arabian"), listOf("3 Shire", "2 Arabian", "1 Thoroughbred")),
            offers["stables"],
        )
        assertEquals(
            listOf(
                listOf("1 Battering Ram"),
                listOf("1 Battering Ram", "1 Ballista"),
                listOf("1 Battering Ram", "1 Ballista", "1 Catapult"),
            ),
            offers["siege-factory"],
        )
    }

    @Test
    fun `every second territory tier adds one drop`() {
        val amounts = listOf(0, 1, 2, 3, 4, 10).map(Factories.stables::outputMultiplier)
        assertEquals(listOf(1, 1, 2, 2, 3, 6), amounts)
    }

    @Test
    fun `the siege factory gets no territory bonus`() {
        assertEquals(1, Factories.siegeFactory.outputMultiplier(10))
    }

    @Test
    fun `factories with inputs get no territory bonus`() {
        val coal = listOf(ItemStack.of(Material.COAL))
        val recipe = ActiveBuildingRecipe("test", Component.text("Test"), input = coal, output = coal)
        val manual = ActiveBuildingDefinition("manual", Component.text("Manual"), (1..3).associateWith { listOf(recipe) })
        assertEquals(1, manual.outputMultiplier(10))
    }
}
