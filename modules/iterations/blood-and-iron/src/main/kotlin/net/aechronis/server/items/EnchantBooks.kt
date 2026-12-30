package net.aechronis.server.items

import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.combat.objects.Item
import net.aechronis.combat.utils.Enchants
import net.aechronis.server.weapons.ability
import net.aechronis.server.weapons.model
import net.aechronis.server.weapons.title
import net.minestom.server.component.DataComponents
import net.minestom.server.event.inventory.InventoryPreClickEvent
import net.minestom.server.inventory.TransactionOption
import net.minestom.server.inventory.click.Click
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material
import net.minestom.server.item.component.EnchantmentList
import net.minestom.server.item.enchant.Enchantment
import net.minestom.server.registry.RegistryKey
import net.minestom.server.tag.Tag

private val ROMAN = listOf("I", "II", "III")

/** Uses left on a book; a book without it has one. */
private val charges = Tag.Integer("blood-and-iron:book-charges")

/** An enchanted book as the factories drop it. They stack, so a run doesn't fill an inventory. */
internal fun enchantBook(
    enchantment: RegistryKey<Enchantment>,
    level: Int,
    uses: Int = 1,
): ItemStack {
    val id = enchantment.key().value()
    val name = "${id.replaceFirstChar(Char::uppercase)} ${ROMAN[level - 1]}"
    return ItemStack
        .of(Material.ENCHANTED_BOOK)
        .with(DataComponents.STORED_ENCHANTMENTS, EnchantmentList(enchantment, level))
        .with(DataComponents.MAX_STACK_SIZE, 16)
        // a cover in the color of its factory's beam; the glint would tint it purple
        .with(DataComponents.ITEM_MODEL, model("book-$id"))
        .with(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, false)
        .withCustomName(title(name))
        .withUses(uses)
}

private fun ItemStack.withUses(uses: Int): ItemStack {
    val hint = ability("Drag onto gear to enchant it")
    return if (uses > 1) {
        withTag(charges, uses).withLore(listOf(hint, ability("$uses charges")))
    } else {
        withTag(charges, null).withLore(listOf(hint, ability("1 charge")))
    }
}

/** [target] with [book]'s enchantments, or null when the book adds nothing to it. */
internal fun enchanted(
    target: ItemStack,
    book: ItemStack,
): ItemStack? {
    // one charge enchants one item, never a whole stack
    if (book.material() != Material.ENCHANTED_BOOK || target.amount() != 1) return null
    val stored = book.get(DataComponents.STORED_ENCHANTMENTS, EnchantmentList.EMPTY)
    var list = target.get(DataComponents.ENCHANTMENTS, EnchantmentList.EMPTY)
    var changed = false
    for ((enchantment, level) in stored.enchantments()) {
        if (Enchants.inertReason(enchantment, target) != null || level <= list.level(enchantment)) continue
        // saddles and the like are wearable too, but only armor protects
        if (enchantment == Enchantment.PROTECTION && Item.getFromItemStack(target) !is ArmorPiece) continue
        list = list.with(enchantment, level)
        changed = true
    }
    return if (changed) target.with(DataComponents.ENCHANTMENTS, list) else null
}

/** Left-clicking gear with a book on the cursor enchants it and uses up one charge. */
internal fun applyEnchantBook(event: InventoryPreClickEvent) {
    val player = event.player
    if (event.isCancelled || event.click !is Click.Left || event.inventory !== player.inventory) return
    val book = player.inventory.cursorItem
    val result = enchanted(player.inventory.getItemStack(event.slot), book) ?: return
    event.isCancelled = true
    val left = (book.getTag(charges) ?: 1) - 1
    if (left == 0) {
        player.inventory.cursorItem = book.consume(1)
    } else if (book.amount() == 1) {
        player.inventory.cursorItem = book.withUses(left)
    } else {
        // the used book leaves the stack; with no room for it, nothing is enchanted
        if (!player.inventory.addItemStack(book.withAmount(1).withUses(left), TransactionOption.ALL_OR_NOTHING)) return
        player.inventory.cursorItem = book.consume(1)
    }
    player.inventory.setItemStack(event.slot, result)
}
