package net.aechronis.logger.ui

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The last result per staff member, dropped 15 minutes after its lookup. Paging reads it and never re-queries. */
private object ResultCache {
    private const val TTL_MILLIS = 15 * 60_000L

    class Result(
        val title: String,
        val count: String,
        val millis: Long?,
        val lines: List<Component>,
        val created: Long = System.currentTimeMillis(),
    ) {
        val expired: Boolean get() = System.currentTimeMillis() - created > TTL_MILLIS
    }

    private val results = ConcurrentHashMap<UUID, Result>()

    fun put(
        staff: UUID,
        result: Result,
    ) {
        results.values.removeIf(Result::expired)
        results[staff] = result
    }

    fun get(staff: UUID): Result? = results[staff]?.takeUnless(Result::expired)
}

/** Shows a result ten lines a page, with a `title · count · time` header and clickable `« n/m »` buttons. */
object PageView {
    const val PER_PAGE = 10

    /** [count] defaults to the line count; lookups pass `2000+` when capped. [millis] is the query time, if any. */
    fun send(
        player: Player,
        title: String,
        lines: List<Component>,
        count: String = lines.size.toString(),
        millis: Long? = null,
    ) {
        ResultCache.put(player.uuid, ResultCache.Result(title, count, millis, lines))
        showPage(player, 1)
    }

    fun showPage(
        player: Player,
        page: Int,
    ) {
        val result = ResultCache.get(player.uuid)
        if (result == null) {
            player.sendMessage(Component.text("[Logger] no recent results to page through", NamedTextColor.GRAY))
            return
        }
        val pages = maxOf(1, (result.lines.size + PER_PAGE - 1) / PER_PAGE)
        val current = page.coerceIn(1, pages)
        player.sendMessage(header(result))
        if (result.lines.isEmpty()) player.sendMessage(Component.text("  no results", NamedTextColor.GRAY))
        result.lines.subList((current - 1) * PER_PAGE, minOf(current * PER_PAGE, result.lines.size)).forEach(player::sendMessage)
        if (pages > 1) player.sendMessage(footer(current, pages))
    }

    private fun header(result: ResultCache.Result): Component {
        var details = " · ${result.count} result${if (result.count == "1") "" else "s"}"
        result.millis?.let { details += " · $it ms" }
        return Component
            .text("[Logger] ", NamedTextColor.GOLD)
            .append(Component.text(result.title, NamedTextColor.YELLOW))
            .append(Component.text(details, NamedTextColor.GRAY))
    }

    private fun footer(
        page: Int,
        pages: Int,
    ): Component =
        Component
            .text()
            .append(button("«", page - 1, page > 1))
            .append(
                Component
                    .text(" $page/$pages ", NamedTextColor.WHITE)
                    .hoverEvent(HoverEvent.showText(Component.text("Click to pick a page")))
                    .clickEvent(ClickEvent.suggestCommand("/logger page ")),
            ).append(button("»", page + 1, page < pages))
            .build()

    private fun button(
        label: String,
        target: Int,
        enabled: Boolean,
    ): Component =
        if (enabled) {
            Component
                .text(label, NamedTextColor.AQUA)
                .hoverEvent(HoverEvent.showText(Component.text("Page $target")))
                .clickEvent(ClickEvent.runCommand("/logger page $target"))
        } else {
            Component.text(label, NamedTextColor.DARK_GRAY)
        }
}
