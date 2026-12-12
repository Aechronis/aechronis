package net.aechronis.logger.ui

import net.aechronis.logger.model.ActivityRow
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockRow
import net.aechronis.logger.model.ContainerRow
import net.aechronis.logger.model.ItemAction
import net.aechronis.logger.model.ItemRow
import net.aechronis.logger.model.LogRow
import net.aechronis.logger.model.MessageKind
import net.aechronis.logger.model.MessageRow
import net.aechronis.logger.model.SessionAction
import net.aechronis.logger.model.SessionRow
import net.aechronis.logger.model.SumRow
import net.aechronis.logger.utils.ItemCodec
import net.aechronis.logger.utils.formatAgo
import net.aechronis.utils.ItemOrigin
import net.kyori.adventure.nbt.TagStringIO
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.minestom.server.component.DataComponents
import net.minestom.server.item.ItemStack
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Shared look for every lookup line: `= player verb TARGET 5m ago`, details and exact time in the hover. */
internal object LogFormat {
    private const val SNBT_MAX = 200
    private val DETAILED = setOf("gamemode", "staffmode", "vanish", "invsee", "bypass", "economy", "rollback", "punish")
    private val timeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    fun time(timestamp: Long): String = timeFormat.format(Instant.ofEpochMilli(timestamp))

    fun ago(timestamp: Long): String = formatAgo(Duration.between(Instant.ofEpochMilli(timestamp), Instant.now())) + " ago"

    /** `minecraft:iron_ingot` -> `IRON_INGOT`; other namespaces stay as written. */
    fun target(key: String): String = if (key.startsWith("minecraft:")) key.removePrefix("minecraft:").uppercase() else key

    fun location(
        x: Int,
        y: Int,
        z: Int,
    ): String = "$x,$y,$z"

    /** A click on the line runs `/logger tp` to [teleport]; [showLocation] also prints it (lookups, not the inspector). */
    fun line(
        actor: String,
        verb: String,
        target: String?,
        timestamp: Long,
        hover: Component,
        teleport: Triple<Int, Int, Int>? = null,
        showLocation: Boolean = false,
    ): Component {
        var component =
            Component
                .text("= ", NamedTextColor.DARK_GRAY)
                .append(Component.text(actor, NamedTextColor.GREEN))
                .append(Component.text(" $verb", NamedTextColor.WHITE))
        if (target != null) component = component.append(Component.text(" $target", NamedTextColor.AQUA))
        component = component.append(Component.text(" ${ago(timestamp)}", NamedTextColor.GRAY))
        var details = hover
        teleport?.let { (x, y, z) ->
            if (showLocation) component = component.append(Component.text(" ${location(x, y, z)}", NamedTextColor.DARK_GRAY))
            component = component.clickEvent(ClickEvent.runCommand("/logger tp $x $y $z"))
            details = details.append(Component.newline()).append(Component.text("Click to teleport", NamedTextColor.DARK_GRAY))
        }
        return component.hoverEvent(HoverEvent.showText(details))
    }

    /** [showIp]: session lines show the address only to staff with `logger.ip`. */
    fun row(
        row: LogRow,
        showLocation: Boolean,
        showIp: Boolean = false,
    ): Component =
        when (row) {
            is BlockRow -> block(row, showLocation)
            is ContainerRow -> container(row, showLocation)
            is ItemRow -> item(row, showLocation)
            is MessageRow -> message(row, showLocation)
            is SessionRow -> session(row, showLocation, showIp)
            is ActivityRow -> activity(row, showLocation)
        }

    private fun position(row: LogRow) = Triple(row.x, row.y, row.z)

    private fun item(
        row: ItemRow,
        showLocation: Boolean,
    ): Component {
        val verb =
            when (row.action) {
                ItemAction.DROP -> "dropped"
                ItemAction.PICKUP -> "picked up"
                ItemAction.CREATIVE_TAKE -> "took (creative)"
                ItemAction.CREATIVE_REMOVE -> "removed (creative)"
                ItemAction.DEATH_DROP -> "dropped on death"
            }
        val material =
            target(
                row.item
                    .material()
                    .key()
                    .asString(),
            )
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Action" to row.action.name,
                    "Location" to location(row.x, row.y, row.z),
                    "Amount" to "${row.amount}",
                ),
                itemDetails(row.item),
            )
        return tainted(line(row.actor.name, verb, "${row.amount}x $material", row.ts, hover, position(row), showLocation), row.origin)
    }

    private fun message(
        row: MessageRow,
        showLocation: Boolean,
    ): Component {
        val text = if (row.kind == MessageKind.CHAT) row.text else "/" + row.text.removePrefix("/")
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Kind" to row.kind.name,
                    "Location" to location(row.x, row.y, row.z),
                    "Cancelled" to if (row.cancelled) "yes" else null,
                ),
            )
        val verb = if (row.kind == MessageKind.CHAT) "said" else "ran"
        val component = line(row.actor.name, verb, text, row.ts, hover, position(row), showLocation)
        return if (row.cancelled) component.append(Component.text(" (cancelled)", NamedTextColor.RED)) else component
    }

    private fun session(
        row: SessionRow,
        showLocation: Boolean,
        showIp: Boolean,
    ): Component {
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Location" to location(row.x, row.y, row.z),
                    "IP" to row.ip?.takeIf { showIp },
                ),
            )
        val verb = if (row.action == SessionAction.JOIN) "joined" else "left"
        return line(row.actor.name, verb, row.ip?.takeIf { showIp }, row.ts, hover, position(row), showLocation)
    }

    private fun activity(
        row: ActivityRow,
        showLocation: Boolean,
    ): Component {
        val verb =
            when (row.kind) {
                "kill" -> "killed"
                "explosion" -> "caused an explosion with"
                "vehicle_place" -> "placed vehicle"
                "vehicle_pickup" -> "picked up vehicle"
                "vehicle_destroy" -> "destroyed vehicle"
                else -> row.kind
            }
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Kind" to row.kind,
                    "Location" to location(row.x, row.y, row.z),
                    "Target" to row.target,
                    "Details" to row.detail,
                ),
            )
        // Staff rows say what happened in the detail, so it goes on the line, not only in the hover.
        val shown = if (row.kind in DETAILED) listOf(row.target, row.detail).filter(String::isNotBlank).joinToString(" ") else row.target
        return line(row.actor.name, verb, shown.ifBlank { null }, row.ts, hover, position(row), showLocation)
    }

    private fun container(
        row: ContainerRow,
        showLocation: Boolean,
    ): Component {
        val amount = kotlin.math.abs(row.amount)
        val material =
            target(
                row.item
                    .material()
                    .key()
                    .asString(),
            )
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Action" to if (row.amount > 0) "DEPOSIT" else "WITHDRAW",
                    "Location" to location(row.x, row.y, row.z),
                    "Amount" to "$amount",
                    "Rolled back" to if (row.rolledBack) "yes" else null,
                ),
                itemDetails(row.item),
            )
        val verb = if (row.amount > 0) "added" else "removed"
        val component = line(row.actor.name, verb, "${amount}x $material", row.ts, hover, Triple(row.x, row.y, row.z), showLocation)
        return tainted(if (row.rolledBack) component.decoration(TextDecoration.STRIKETHROUGH, true) else component, row.origin)
    }

    private fun block(
        row: BlockRow,
        showLocation: Boolean,
    ): Component {
        val verb =
            when (row.action) {
                BlockAction.BREAK -> "broke"
                BlockAction.PLACE -> "placed"
                BlockAction.WORLDEDIT -> "edited"
                BlockAction.EXPLODE -> "exploded"
                BlockAction.REGEN -> "restored"
                BlockAction.CLICK -> "clicked"
            }
        val state = if (row.action.removes) row.oldState else row.newState
        val hover =
            hover(
                listOf(
                    "Time" to time(row.ts),
                    "Action" to row.action.name,
                    "Location" to location(row.x, row.y, row.z),
                    "Old" to row.oldState,
                    "New" to row.newState,
                    "Old NBT" to snbt(row.oldNbt),
                    "New NBT" to snbt(row.newNbt),
                    "Rolled back" to if (row.rolledBack) "yes" else null,
                ),
            )
        val position = Triple(row.x, row.y, row.z)
        val component = line(row.actor.name, verb, target(state.substringBefore('[')), row.ts, hover, position, showLocation)
        return tainted(if (row.rolledBack) component.decoration(TextDecoration.STRIKETHROUGH, true) else component, row.origin)
    }

    /** An orange `[C]` after a row that moved a staff-made stack, with where it came from in its own hover. */
    private fun tainted(
        line: Component,
        origin: ItemOrigin.Origin?,
    ): Component {
        if (origin == null) return line
        val hover = hover(listOf("Staff-made" to origin.source, "By" to origin.actorName))
        return line.append(
            Component
                .text(" [C]", NamedTextColor.GOLD)
                .decoration(TextDecoration.STRIKETHROUGH, false)
                .hoverEvent(HoverEvent.showText(hover)),
        )
    }

    /** `#sum` group: `= player broke 12x STONE`. */
    fun sum(row: SumRow): Component =
        Component
            .text("= ", NamedTextColor.DARK_GRAY)
            .append(Component.text(row.user, NamedTextColor.GREEN))
            .append(Component.text(" ${row.action}", NamedTextColor.WHITE))
            .append(Component.text(" ${row.count}x", NamedTextColor.GOLD))
            .append(Component.text(" ${target(row.material)}", NamedTextColor.AQUA))

    /** Block entity NBT as SNBT, cut to fit a hover. */
    private fun snbt(bytes: ByteArray?): String? {
        val tag = ItemCodec.decodeBlockNbt(bytes) ?: return null
        val text = TagStringIO.tagStringIO().asString(tag)
        return if (text.length > SNBT_MAX) text.take(SNBT_MAX) + "…" else text
    }

    /** Null values are skipped; blank values too. Extra components (item lore) are appended as-is. */
    fun hover(
        rows: List<Pair<String, String?>>,
        extra: List<Component> = emptyList(),
    ): Component {
        val lines =
            rows.mapNotNull { (label, value) ->
                value?.takeIf(String::isNotBlank)?.let {
                    Component
                        .text("$label: ", NamedTextColor.GRAY)
                        .append(Component.text(it, NamedTextColor.WHITE))
                }
            } + extra
        return Component.join(JoinConfiguration.newlines(), lines)
    }

    /** Custom name and lore of an item, when it has any. */
    fun itemDetails(item: ItemStack): List<Component> {
        val details = mutableListOf<Component>()
        item.get(DataComponents.CUSTOM_NAME)?.let {
            details += Component.text("Item Name: ", NamedTextColor.GRAY).append(it)
        }
        val lore = item.get(DataComponents.LORE).orEmpty()
        if (lore.isNotEmpty()) {
            details += Component.text("Lore:", NamedTextColor.GRAY)
            details += lore
        }
        return details
    }
}
