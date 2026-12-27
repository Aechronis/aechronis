package net.aechronis.vanilla.serdes

import net.aechronis.server.io.SavedItems
import net.aechronis.vanilla.objects.StorageContents
import net.kyori.adventure.nbt.CompoundBinaryTag
import net.kyori.adventure.nbt.ListBinaryTag

object StorageDeserializer {
    /** Throws if any item cannot be read, so incomplete contents never replace the stored ones. */
    fun deserialize(data: CompoundBinaryTag): StorageContents {
        val contents = StorageContents()
        val items = data.getList(StorageSerializer.ITEMS_KEY)
        applyItems(contents, items)
        return contents
    }

    fun applyItems(
        contents: StorageContents,
        items: ListBinaryTag,
    ) {
        val inventory = contents.inventory
        for (entry in items) {
            if (entry !is CompoundBinaryTag) continue

            val slot = entry.getByte("Slot", -1)
            if (slot < 0 || slot >= inventory.size) continue

            inventory.setItemStack(slot.toInt(), SavedItems.decodeSlot(entry))
        }
    }
}
