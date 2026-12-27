package net.aechronis.server.io

import net.kyori.adventure.key.Key
import net.kyori.adventure.nbt.BinaryTag
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.kyori.adventure.nbt.StringBinaryTag
import net.minestom.server.MinecraftServer
import net.minestom.server.item.ItemStack
import net.minestom.server.registry.Registries

/**
 * Decodes every item this server has stored. Minestom rejects a whole item over one component it does not know,
 * so component data from before Minecraft 26.4 is rewritten first. Current data passes through unchanged.
 */
object SavedItems {
    private const val REMOVED_SOUND = "minecraft:intentionally_empty"
    private const val MAX_NESTED_COUNT = 99

    private val renamed = mapOf("minecraft:swing_animation" to "minecraft:attack_animation")
    private val removed = setOf("minecraft:map_color")

    /** Free-form data that Minestom does not interpret. */
    private val opaque =
        setOf("minecraft:custom_data", "minecraft:entity_data", "minecraft:block_entity_data", "minecraft:bucket_entity_data")
    private val itemLists = setOf("minecraft:container", "minecraft:bundle_contents", "minecraft:charged_projectiles")
    private val potSides = listOf("back", "left", "right", "front")

    /** Throws if the item cannot be read. Callers must then keep the stored data instead of saving over it. */
    fun decode(
        nbt: CompoundBinaryTag,
        registries: Registries = MinecraftServer.process(),
    ): ItemStack = ItemStack.fromItemNBT(migrateCompound(nbt), registries)

    /** Reads an inventory entry, which is an item with its slot stored next to it. */
    fun decodeSlot(entry: CompoundBinaryTag): ItemStack = decode(entry.remove("Slot"))

    private fun migrate(tag: BinaryTag): BinaryTag =
        when (tag) {
            is CompoundBinaryTag -> migrateCompound(tag)
            is ListBinaryTag -> listOfTags(tag.map(::migrate))
            else -> tag
        }

    private fun migrateCompound(tag: CompoundBinaryTag): CompoundBinaryTag {
        val result = CompoundBinaryTag.builder()
        for ((key, value) in tag) {
            if (key.endsWith("sound") && value.isRemovedSound()) continue
            result.put(key, if (key == "components" && value is CompoundBinaryTag) migrateComponents(value) else migrate(value))
        }
        return result.build()
    }

    private fun migrateComponents(components: CompoundBinaryTag): CompoundBinaryTag {
        val result = CompoundBinaryTag.builder()
        for ((key, value) in components) {
            // A leading ! removes a default component. The namespace is optional.
            val prefix = if (key.startsWith("!")) "!" else ""
            val name = Key.key(key.removePrefix("!")).asString()
            if (name in removed || value.isRemovedSound()) continue
            result.put(prefix + (renamed[name] ?: name), migrateValue(name, value))
        }
        return result.build()
    }

    private fun migrateValue(
        name: String,
        value: BinaryTag,
    ): BinaryTag =
        when {
            name in opaque -> value
            name in itemLists && value is ListBinaryTag -> listOfTags(value.flatMap(::nestedStacks))
            name == "minecraft:tooltip_display" && value is CompoundBinaryTag -> migrateTooltip(value)
            name == "minecraft:pot_decorations" && value is ListBinaryTag -> migratePot(value)
            else -> migrate(value)
        }

    /** Nested items must now have a count of 1 to 99, so air is dropped and larger stacks are split. */
    private fun nestedStacks(tag: BinaryTag): List<BinaryTag> {
        val item = migrate(tag) as? CompoundBinaryTag ?: return listOf(tag)
        if (item.getString("id") == "minecraft:air") return emptyList()
        val count = item.getInt("count", 1)
        if (count <= MAX_NESTED_COUNT) return listOf(item)
        return (0 until count step MAX_NESTED_COUNT).map { item.putInt("count", minOf(MAX_NESTED_COUNT, count - it)) }
    }

    private fun migrateTooltip(tooltip: CompoundBinaryTag): CompoundBinaryTag {
        val hidden = tooltip.get("hidden_components") as? ListBinaryTag ?: return tooltip
        val names = hidden.map { Key.key((it as StringBinaryTag).value()).asString() }.filter { it !in removed }
        return tooltip.put("hidden_components", listOfTags(names.map { StringBinaryTag.stringBinaryTag(renamed[it] ?: it) }))
    }

    /** Pot sides used to be a list of materials, with a brick for a plain side. */
    private fun migratePot(sides: ListBinaryTag): CompoundBinaryTag {
        val result = CompoundBinaryTag.builder()
        potSides.forEachIndexed { index, side ->
            val material = sides.elementAtOrNull(index) as? StringBinaryTag ?: return@forEachIndexed
            if (material.value() != "minecraft:brick") result.put(side, CompoundBinaryTag.builder().put("id", material).build())
        }
        return result.build()
    }

    // Text lists such as lore can mix strings and compounds.
    private fun listOfTags(tags: List<BinaryTag>): ListBinaryTag = ListBinaryTag.heterogeneousListBinaryTag().add(tags).build()

    private fun BinaryTag.isRemovedSound() = this is StringBinaryTag && value() == REMOVED_SOUND
}
