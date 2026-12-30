package net.aechronis.nodes.objects

import net.kyori.adventure.text.Component
import net.minestom.server.instance.block.Block
import net.minestom.server.item.ItemStack

data class ActiveBuildingRecipe(
    val name: String,
    val displayName: Component,
    val input: List<ItemStack>,
    val output: List<ItemStack>,
)

/**
 * An [automatic] building needs no inputs: it repeats the recipe its town picked (the first one until then)
 * while a town owns the territory, and drops more in territories with a higher tier.
 */
data class ActiveBuildingDefinition(
    val name: String,
    val displayName: Component,
    val recipes: Map<Int, List<ActiveBuildingRecipe>>,
    val automatic: Boolean = false,
    /** Stained glass that colors the beam, darker each building tier; without it the beam is plain green. */
    val beamGlass: Block? = null,
    /** False keeps an automatic building at its own amount in any territory. */
    val territoryBonus: Boolean = true,
) {
    init {
        require(name.matches(Regex("[a-z0-9_-]+"))) { "Invalid active building name: $name" }
        require(recipes.keys == (MIN_TIER..MAX_TIER).toSet()) { "$name needs recipes for tiers 1–3" }
        recipes.values.forEach { tierRecipes ->
            require(tierRecipes.size in 1..9) { "$name needs 1–9 recipes per tier" }
            require(tierRecipes.map { it.name }.distinct().size == tierRecipes.size) { "$name has duplicate recipe names" }
            tierRecipes.forEach { recipe ->
                require(recipe.name.isNotBlank())
                require(recipe.input.isEmpty() == automatic && recipe.output.isNotEmpty())
                require((recipe.input + recipe.output).all { !it.isAir && it.amount() > 0 })
            }
        }
    }

    /** Every second territory tier (0-10) adds one more output to an automatic building. */
    fun outputMultiplier(territoryTier: Int): Int = if (automatic && territoryBonus) 1 + territoryTier / 2 else 1
}
