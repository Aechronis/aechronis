package net.aechronis.server.constants

import net.aechronis.bundles.objects.Bundle
import net.aechronis.combat.objects.ArmorPiece
import net.aechronis.horses.objects.HorseType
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
    private const val ROW_SIZE = 9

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
        // One chest row per category. The number is the cost in kill points.
        listOf(
            // kits
            row(lightKit to 0, mediumKit to 0, kit("Heavy Set", Armor.heavy) to 1),
            // melee
            row(
                spear.toItemStack() to 0,
                swordbreaker.toItemStack() to 0,
                pike.toItemStack() to 0,
                bastardSword.toItemStack() to 1,
                handAxe.toItemStack() to 1,
                pernach.toItemStack() to 2,
                shestoper.toItemStack() to 3,
            ),
            // bow and supplies
            row(
                longBow.toItemStack() to 1,
                arrows to 0,
                bandage.toItemStack().withAmount(16) to 0,
                steak to 0,
                ItemStack.of(Material.OAK_FENCE, 16) to 0,
                ItemStack.of(Material.IRON_PICKAXE) to 0,
            ),
            // cavalry
            row(
                ItemStack.of(Material.SADDLE) to 0,
                HorseType.SHIRE.egg() to 1,
                HorseType.ARABIAN.egg() to 2,
                HorseType.THOROUGHBRED.egg() to 3,
                lance.toItemStack() to 5,
            ),
            // siege; ammo is free until it gets a crafting recipe
            row(
                SiegeEngines.batteringRam.toItemStack() to 5,
                SiegeEngines.ballista.toItemStack() to 8,
                SiegeEngines.catapult.toItemStack() to 12,
                SiegeEngines.ballistaBolt.toItemStack().withAmount(16) to 0,
                SiegeEngines.catapultStone.toItemStack().withAmount(16) to 0,
            ),
        ).flatten()
    }

    /** One chest row with [stock] centered and empty slots around it. */
    private fun row(vararg stock: Pair<ItemStack, Int>): List<ShopItem> {
        val gap = ShopItem(ItemStack.AIR, cooldownTicks = 0, cost = 0)
        val left = (ROW_SIZE - stock.size) / 2
        return List(left) { gap } +
            stock.map { (item, cost) -> ShopItem(item, cooldownTicks = 0, cost = cost) } +
            List(ROW_SIZE - left - stock.size) { gap }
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
