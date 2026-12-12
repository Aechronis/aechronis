package net.aechronis.logger.commands

import net.aechronis.logger.Logger
import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import java.util.Locale

class Status : Command("status", "logger.status") {
    init {
        setSenderDefaultExecutor { sender, _ ->
            val stats = Logger.store.stats()

            fun row(
                label: String,
                value: String,
            ) = sender.sendMessage(
                Component.text("  $label: ", NamedTextColor.GRAY).append(Component.text(value, NamedTextColor.WHITE)),
            )

            fun Map<String, Number>.show(format: String) =
                entries.sortedBy { it.key }.joinToString { "${it.key} ${String.format(Locale.ROOT, format, it.value)}" }.ifEmpty { "-" }
            sender.sendMessage(Component.text("[Logger] store status", NamedTextColor.GOLD))
            row("Queue", "${stats.queueDepth} / ${stats.queueCapacity}")
            row("Dropped / failed", "${stats.dropped} / ${stats.failed}")
            row("Batch", String.format(Locale.ROOT, "last %d, avg %.0f", stats.lastBatch, stats.averageBatch))
            row("Commit", String.format(Locale.ROOT, "p50 %.1f ms, p99 %.1f ms", stats.commitP50Millis, stats.commitP99Millis))
            row("Rows/s", stats.rowsPerSecond.show("%.0f"))
            row("Rows since start", stats.totalRows.show("%d"))
            row("Files", "${stats.files.size}, ${megabytes(stats.files.sumOf { it.second })}")
            stats.files.forEach { (name, size) -> row("  $name", megabytes(size)) }
        }
    }

    private fun megabytes(bytes: Long) = String.format(Locale.ROOT, "%.1f MB", bytes / 1_048_576.0)
}
