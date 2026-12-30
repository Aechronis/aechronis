package net.aechronis.server.constants

import net.aechronis.bundles.objects.Bundle
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.killshop.objects.ShopItem
import net.aechronis.server.items.bandage
import net.aechronis.server.weapons.bastardSword
import net.aechronis.server.weapons.handAxe
import net.aechronis.server.weapons.javelin
import net.aechronis.server.weapons.lance
import net.aechronis.server.weapons.longBow
import net.aechronis.server.weapons.longsword
import net.aechronis.server.weapons.pernach
import net.aechronis.server.weapons.pike
import net.aechronis.server.weapons.roundShield
import net.aechronis.server.weapons.shestoper
import net.aechronis.server.weapons.shortBow
import net.aechronis.server.weapons.spear
import net.aechronis.server.weapons.swordbreaker
import net.aechronis.server.weapons.title
import net.minestom.server.component.DataComponents
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material

/** `/shop` stock. Kits are bundles that unpack into fixed player inventory slots. */
object ShopCatalog {
    private const val OFF_HAND_SLOT = 45

    val items: List<ShopItem> by lazy {
        val arrows = ItemStack.of(Material.ARROW, 64)
        val steak = ItemStack.of(Material.COOKED_BEEF, 32)
        val lightKit =
            kit(
                "Light Kit",
                Armor.light,
                mapOf(
                    0 to spear.toItemStack(),
                    1 to shortBow.toItemStack(),
                    2 to steak,
                    3 to bandage.toItemStack().withAmount(10),
                    9 to arrows,
                    10 to arrows,
                ),
            )
        val mediumKit =
            kit(
                "Medium Kit",
                Armor.medium,
                mapOf(
                    0 to longsword.toItemStack(),
                    1 to javelin.toItemStack(),
                    2 to steak,
                    3 to bandage.toItemStack().withAmount(10),
                    OFF_HAND_SLOT to roundShield.toItemStack(),
                ),
            )
        val free =
            listOf(
                lightKit,
                mediumKit,
                spear.toItemStack(),
                swordbreaker.toItemStack(),
                pike.toItemStack(),
                arrows,
                bandage.toItemStack().withAmount(16),
                steak,
                ItemStack.of(Material.SADDLE),
                // free until siege ammo gets a crafting recipe
                SiegeEngines.ballistaBolt.toItemStack().withAmount(16),
                SiegeEngines.catapultStone.toItemStack().withAmount(16),
            )
        val priced =
            listOf(
                kit("Heavy Set", Armor.heavy) to 1,
                longBow.toItemStack() to 1,
                bastardSword.toItemStack() to 1,
                handAxe.toItemStack() to 1,
                pernach.toItemStack() to 2,
                shestoper.toItemStack() to 3,
                lance.toItemStack() to 3,
            )
        (free.map { it to 0 } + priced).map { (item, cost) -> ShopItem(item, cooldownTicks = 0, cost = cost) }
    }

    private fun kit(
        name: String,
        armor: List<ArmorPiece>,
        carried: Map<Int, ItemStack> = emptyMap(),
    ): ItemStack {
        val worn = armor.associate { it.slot.armorSlot() to it.toItemStack() }
        return Bundle(carried + worn).makeBundle().with(DataComponents.ITEM_NAME, title(name))
    }
}
