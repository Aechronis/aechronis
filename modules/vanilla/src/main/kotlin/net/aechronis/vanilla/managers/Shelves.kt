package net.aechronis.vanilla.managers

import net.aechronis.server.io.SavedItems
import net.aechronis.server.modules.ModuleBlocks
import net.aechronis.utils.events.BlockLogAction
import net.aechronis.utils.events.logPlayerBlockChange
import net.aechronis.vanilla.Vanilla
import net.kyori.adventure.key.Key
import net.kyori.adventure.nbt.BinaryTagTypes
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.MinecraftServer
import net.minestom.server.entity.Player
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockHandler
import net.minestom.server.item.ItemStack
import net.minestom.server.tag.Tag

object Shelves {
    private const val ITEMS = "Items"

    fun init() {
        Block
            .staticRegistry()
            .values()
            .filter { it.key().asString().endsWith("_shelf") }
            .forEach { block -> ModuleBlocks.registerHandler(block.key()) { ShelfHandler(block.defaultState()) } }
        Vanilla.eventNode.addListener(PlayerBlockBreakEvent::class.java, ::onBreak)
    }

    private fun onBreak(event: PlayerBlockBreakEvent) {
        if (event.isCancelled || !isShelf(event.block)) return
        val stored = readItems(event.player, event.block)
        if (stored == null) {
            event.isCancelled = true
            return
        }
        val instance = event.instance
        val position = event.blockPosition
        val dropPosition = position.add(0.5, 0.5, 0.5).asPos()
        stored.filterNot(ItemStack::isAir).forEach { Items.spawn(instance, dropPosition, it) }
    }

    private fun isShelf(block: Block): Boolean = block.key().asString().endsWith("_shelf")

    /** Null if a stored item cannot be read. The shelf must then be left as it is. */
    private fun readItems(
        player: Player,
        block: Block,
    ): MutableList<ItemStack>? =
        runCatching { items(block) }
            .onFailure { error ->
                System.err.println("Failed to read a shelf used by ${player.username}: ${error.message}")
                player.sendMessage(Component.text("This shelf holds an unreadable item. Please contact staff.", NamedTextColor.RED))
            }.getOrNull()

    private fun items(block: Block): MutableList<ItemStack> {
        val result = MutableList(3) { ItemStack.AIR }
        for (entry in block.nbtOrEmpty().getList(ITEMS, BinaryTagTypes.COMPOUND)) {
            val compound = entry as? CompoundBinaryTag ?: continue
            val slot = compound.getByte("Slot", (-1).toByte()).toInt()
            if (slot !in result.indices) continue
            result[slot] = SavedItems.decodeSlot(compound)
        }
        return result
    }

    private fun withItems(
        block: Block,
        values: List<ItemStack>,
    ): Block {
        val nbt = ListBinaryTag.builder(BinaryTagTypes.COMPOUND)
        values.forEachIndexed { slot, item ->
            if (item.isAir) return@forEachIndexed
            val entry = CompoundBinaryTag.builder().putByte("Slot", slot.toByte())
            item.toItemNBT().keySet().forEach { key -> entry.put(key, item.toItemNBT().get(key)!!) }
            nbt.add(entry.build())
        }
        val handler = MinecraftServer.getBlockManager().getHandler(block.key().asString())
        return block.withNbt(block.nbtOrEmpty().put(ITEMS, nbt.build())).withHandler(handler)
    }

    private class ShelfHandler(
        private val type: Block,
    ) : BlockHandler {
        override fun getKey(): Key = type.key()

        override fun getBlockEntityTags(): Collection<Tag<*>> = listOf(Tag.NBT(ITEMS))

        override fun onInteract(interaction: BlockHandler.Interaction): Boolean {
            if (interaction.hand != net.minestom.server.entity.PlayerHand.MAIN) return false
            if (interaction.block.getProperty("powered") == "true") {
                swapPoweredGroup(interaction)
                return false
            }
            val slot = slotAt(interaction.block, interaction.cursorPosition)
            val stored = readItems(interaction.player, interaction.block) ?: return false
            val held = interaction.player.itemInMainHand
            interaction.player.itemInMainHand = stored[slot]
            stored[slot] = held
            val updated = withItems(interaction.block, stored)
            interaction.instance.setBlock(interaction.blockPosition, updated, false)
            logPlayerBlockChange(
                interaction.player,
                BlockLogAction.PLACE,
                interaction.instance,
                interaction.blockPosition,
                interaction.block,
                updated,
            )
            return false
        }
    }

    private fun swapPoweredGroup(interaction: BlockHandler.Interaction) {
        val facing = interaction.block.getProperty("facing") ?: return
        val axisX = facing == "north" || facing == "south"
        val origin = interaction.blockPosition
        val candidates =
            (-2..2)
                .mapNotNull { offset ->
                    val position =
                        if (axisX) {
                            origin.add(offset.toDouble(), 0.0, 0.0)
                        } else {
                            origin.add(0.0, 0.0, offset.toDouble())
                        }
                    val block = interaction.instance.getBlock(position)
                    if (isShelf(block) &&
                        block.getProperty("powered") == "true" &&
                        block.getProperty("facing") == facing
                    ) {
                        position
                    } else {
                        null
                    }
                }.sortedBy { if (axisX) it.x() else it.z() }
        val center = candidates.indexOfFirst { it.sameBlock(origin) }
        if (center < 0) return
        val start = (center - 2).coerceAtLeast(0)
        val group = candidates.drop(start).take(3)
        if (group.isEmpty()) return

        // Read every shelf before moving anything.
        val shelves = group.map { readItems(interaction.player, interaction.instance.getBlock(it)) ?: return }
        val hotbarStart = 9 - group.size * 3
        group.forEachIndexed { shelfIndex, position ->
            val block = interaction.instance.getBlock(position)
            val stored = shelves[shelfIndex]
            repeat(3) { slot ->
                val hotbarSlot = hotbarStart + shelfIndex * 3 + slot
                val playerItem = interaction.player.inventory.getItemStack(hotbarSlot)
                interaction.player.inventory.setItemStack(hotbarSlot, stored[slot])
                stored[slot] = playerItem
            }
            val updated = withItems(block, stored)
            interaction.instance.setBlock(position, updated, false)
            logPlayerBlockChange(interaction.player, BlockLogAction.PLACE, interaction.instance, position, block, updated)
        }
    }

    private fun net.minestom.server.coordinate.Point.sameBlock(other: net.minestom.server.coordinate.Point): Boolean =
        x().toInt() == other.x().toInt() && y().toInt() == other.y().toInt() && z().toInt() == other.z().toInt()

    private fun slotAt(
        block: Block,
        cursor: net.minestom.server.coordinate.Point,
    ): Int {
        val coordinate =
            when (block.getProperty("facing")) {
                "north" -> cursor.x()
                "south" -> 1.0 - cursor.x()
                "east" -> 1.0 - cursor.z()
                "west" -> cursor.z()
                else -> cursor.x()
            }
        return (coordinate * 3.0).toInt().coerceIn(0, 2)
    }
}
