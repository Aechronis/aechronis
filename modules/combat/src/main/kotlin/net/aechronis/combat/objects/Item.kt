package net.aechronis.combat.objects

import net.aechronis.combat.constants.Tags
import net.aechronis.combat.utils.Enchants
import net.kyori.adventure.text.Component
import net.minestom.server.component.DataComponents
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.EnchantmentList
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.registry.RegistryKey

typealias EnchantLevels = Map<RegistryKey<Enchantment>, Int>

open class Item(
    val name: String,
    val itemName: Component,
    val itemLore: List<Component> = emptyList(),
    val itemModel: String = "${Tags.NAMESPACE}:$name",
    val material: Material = Material.ECHO_SHARD,
    val enchants: EnchantLevels = emptyMap(),
) {
    open fun toItemStack(): ItemStack {
        val stack =
            ItemStack
                .of(material)
                .withItemModel(itemModel)
                .withCustomName(itemName)
                .withLore(itemLore)
                .withTag(Tags.name, name)
        return if (enchants.isEmpty()) stack else stack.with(DataComponents.ENCHANTMENTS, EnchantmentList(enchants))
    }

    companion object {
        val registeredItems: HashMap<String, Item> = hashMapOf()

        fun registerItems(vararg items: Item) {
            require(items.map { it.name }.distinct().size == items.size) { "Duplicate names in item catalogue" }
            require(items.none { it.name in registeredItems }) { "An item name is already registered" }
            for (item in items) {
                for (enchantment in item.enchants.keys) {
                    val inert = Enchants.inertReason(enchantment, item)
                    require(inert == null) { "${enchantment.name()} on ${item.name} would do nothing: $inert" }
                }
            }
            for (item in items) {
                registeredItems[item.name] = item
            }
        }

        fun getFromName(name: String): Item? = registeredItems[name]

        fun getFromItemStack(itemStack: ItemStack): Item? = registeredItems[itemStack.getTag(Tags.name)]
    }
}
