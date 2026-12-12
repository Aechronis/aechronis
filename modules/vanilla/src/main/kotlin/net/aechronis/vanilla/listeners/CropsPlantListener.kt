package net.aechronis.vanilla.listeners

import net.aechronis.utils.events.BlockLogAction
import net.aechronis.utils.events.logPlayerBlockChange
import net.aechronis.vanilla.Vanilla
import net.aechronis.vanilla.managers.Crops
import net.aechronis.vanilla.managers.Items
import net.aechronis.vanilla.objects.BlockKey
import net.aechronis.vanilla.objects.CropType
import net.aechronis.vanilla.objects.CropsPlantedCrop
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.entity.GameMode
import net.minestom.server.entity.PlayerHand
import net.minestom.server.event.player.PlayerBlockBreakEvent
import net.minestom.server.event.player.PlayerBlockInteractEvent
import net.minestom.server.event.player.PlayerBlockPlaceEvent
import net.minestom.server.instance.block.Block
import net.minestom.server.instance.block.BlockFace
import net.minestom.server.item.ItemStack
import net.minestom.server.item.Material

object CropsPlantListener {
    private val hoes =
        setOf(
            Material.WOODEN_HOE,
            Material.STONE_HOE,
            Material.IRON_HOE,
            Material.GOLDEN_HOE,
            Material.DIAMOND_HOE,
            Material.NETHERITE_HOE,
        )

    fun onInteract(event: PlayerBlockInteractEvent) {
        if (event.isCancelled) return
        if (hoe(event)) return
        if (event.hand != PlayerHand.MAIN) return
        val player = event.player
        val cropType = CropType.fromSeed(player.itemInMainHand.material()) ?: return
        val block = event.block
        if (!block.compare(Block.FARMLAND)) return

        val instance = player.instance ?: return
        val cropPos: BlockVec = event.blockPosition.add(0, 1, 0)
        if (!instance.getBlock(cropPos).air()) return
        event.isCancelled = true

        val crop = cropType.cropBlock.withProperty("age", "0")
        instance.setBlock(cropPos, crop)
        logPlayerBlockChange(player, BlockLogAction.PLACE, instance, cropPos, Block.AIR, crop)
        Crops.crops[BlockKey(instance, cropPos.asVec())] = CropsPlantedCrop(cropType, System.currentTimeMillis(), 0)

        if (player.gameMode == GameMode.CREATIVE) return

        val held = player.itemInMainHand
        player.itemInMainHand =
            if (held.amount() > 1) held.withAmount(held.amount() - 1) else ItemStack.AIR
    }

    private fun hoe(event: PlayerBlockInteractEvent): Boolean {
        val player = event.player
        val held = player.getItemInHand(event.hand)
        if (held.material() !in hoes) return false

        val above = event.instance.getBlock(event.blockPosition.add(0, 1, 0))
        val result = hoeResult(event.block, above, event.blockFace) ?: return false

        event.isCancelled = true
        event.isBlockingItemUse = true
        event.instance.setBlock(event.blockPosition, result)
        logPlayerBlockChange(player, BlockLogAction.PLACE, event.instance, event.blockPosition, event.block, result)

        if (event.block.compare(Block.ROOTED_DIRT)) {
            Items.spawn(
                event.instance,
                event.blockPosition.add(0.5, 1.2, 0.5).asPos(),
                ItemStack.of(Material.HANGING_ROOTS),
            )
        }

        return true
    }

    internal fun hoeResult(
        block: Block,
        above: Block,
        face: BlockFace,
    ): Block? =
        if (face != BlockFace.BOTTOM &&
            above.air() &&
            (
                block.compare(Block.GRASS_BLOCK) ||
                    block.compare(Block.DIRT) ||
                    block.compare(Block.DIRT_PATH)
            )
        ) {
            Block.FARMLAND.withProperty(
                "moisture",
                if (block.compare(Block.GRASS_BLOCK) || block.compare(Block.DIRT)) "7" else "0",
            )
        } else {
            null
        }

    fun onPlace(event: PlayerBlockPlaceEvent) {
        val placed = event.block
        val isCrop = CropType.ALL.any { placed.compare(it.cropBlock) }
        if (!isCrop) return

        val instance =
            event.player.instance ?: run {
                event.isCancelled = true
                return
            }
        val belowPos = event.blockPosition.sub(0, 1, 0)
        if (!instance.getBlock(belowPos).compare(Block.FARMLAND)) {
            event.isCancelled = true
        }
    }

    fun onBreak(event: PlayerBlockBreakEvent) {
        if (event.isCancelled) return
        val block = event.block
        val pos = event.blockPosition
        val instance = event.player.instance ?: return

        // crop broken
        val cropType = CropType.fromBlock(block)
        if (cropType != null) {
            event.isCancelled = true
            val age = block.getProperty("age")?.toIntOrNull() ?: 0
            Crops.crops.remove(BlockKey(instance, pos.asVec()))
            instance.setBlock(pos, Block.AIR)
            val drops = CropType.drops(cropType, age)
            val dropPos = pos.add(0.5, 0.5, 0.5).asPos()
            for (stack in drops) {
                if (!stack.isAir && stack.amount() > 0) Items.spawn(instance, dropPos, stack)
            }
            return
        }
        // crop block broken
        if (block.compare(Block.FARMLAND)) {
            val abovePos = pos.add(0, 1, 0) // or Vec(x, y+1, z)
            val aboveBlock = instance.getBlock(abovePos)
            val aboveCrop = CropType.fromBlock(aboveBlock) ?: return
            val age = aboveBlock.getProperty("age")?.toIntOrNull() ?: 0
            Crops.crops.remove(BlockKey(instance, abovePos.asVec()))
            instance.setBlock(abovePos, Block.AIR)
            val aboveDropPos = abovePos.add(0.5, 0.5, 0.5).asPos()
            for (stack in CropType.drops(aboveCrop, age)) {
                if (!stack.isAir && stack.amount() > 0) Items.spawn(instance, aboveDropPos, stack)
            }
            return
        }
    }

    fun init() {
        Vanilla.eventNode.addListener(PlayerBlockBreakEvent::class.java, CropsPlantListener::onBreak)
        Vanilla.eventNode.addListener(PlayerBlockInteractEvent::class.java, CropsPlantListener::onInteract)
        Vanilla.eventNode.addListener(PlayerBlockPlaceEvent::class.java, CropsPlantListener::onPlace)
    }
}
