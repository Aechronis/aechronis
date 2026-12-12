package net.aechronis.utils

import net.kyori.adventure.nbt.CompoundBinaryTag
import net.minestom.server.command.CommandSender
import net.minestom.server.component.DataComponents
import net.minestom.server.entity.Player
import net.minestom.server.item.ItemStack
import net.minestom.server.item.component.CustomData
import java.util.UUID

/**
 * A hidden mark on items staff created (creative menu, `/give`, a logger snapshot restore): where they
 * came from and who made them. It lives in the item's custom data, so it follows the stack through drops,
 * containers and trades, and marked stacks never merge with unmarked ones. It holds no time, so stacks the
 * same staff member made the same way still stack with each other. The logger flags every later move of a
 * marked stack and keeps when it first saw each mark.
 */
object ItemOrigin {
    const val CREATIVE = "creative"
    const val GIVE = "give"
    const val RESTORE = "restore"

    private const val KEY = "aechronis:origin"

    data class Origin(
        val source: String,
        val actorUuid: UUID?,
        val actorName: String,
    )

    /** [stack] marked as made by [actor] (a player, or the console when null or not a player) through [source]. */
    fun tag(
        stack: ItemStack,
        source: String,
        actor: CommandSender?,
    ): ItemStack {
        val player = actor as? Player
        return withOrigin(stack, Origin(source, player?.uuid, player?.username ?: "#console"))
    }

    fun withOrigin(
        stack: ItemStack,
        origin: Origin,
    ): ItemStack {
        if (stack.isAir) return stack
        val tag =
            CompoundBinaryTag
                .builder()
                .putString("source", origin.source)
                .putString("actor", origin.actorUuid?.toString().orEmpty())
                .putString("name", origin.actorName)
                .build()
        val data = stack.get(DataComponents.CUSTOM_DATA)?.nbt() ?: CompoundBinaryTag.empty()
        return stack.with(DataComponents.CUSTOM_DATA, CustomData(data.put(KEY, tag)))
    }

    fun origin(stack: ItemStack): Origin? {
        val tag = stack.get(DataComponents.CUSTOM_DATA)?.nbt()?.get(KEY) as? CompoundBinaryTag ?: return null
        return Origin(
            tag.getString("source"),
            tag.getString("actor").takeIf(String::isNotEmpty)?.let(UUID::fromString),
            tag.getString("name"),
        )
    }

    fun isTainted(stack: ItemStack): Boolean = stack.get(DataComponents.CUSTOM_DATA)?.nbt()?.get(KEY) != null

    /** [stack] without the mark, as if it had never had one. */
    fun strip(stack: ItemStack): ItemStack {
        val data = stack.get(DataComponents.CUSTOM_DATA)?.nbt() ?: return stack
        if (data.get(KEY) == null) return stack
        val rest = data.remove(KEY)
        return if (rest.size() == 0) stack.without(DataComponents.CUSTOM_DATA) else stack.with(DataComponents.CUSTOM_DATA, CustomData(rest))
    }
}
