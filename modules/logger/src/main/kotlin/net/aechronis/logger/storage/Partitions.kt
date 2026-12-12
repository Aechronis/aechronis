package net.aechronis.logger.storage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.sql.SQLException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** The `logger/v2/week-YYYY-MM-DD.db` files, one per UTC week starting Monday. */
internal class Partitions(
    private val dir: Path,
) : AutoCloseable {
    private val open = HashMap<LocalDate, WeekFile>()

    init {
        Files.createDirectories(dir)
    }

    fun path(start: LocalDate): Path = dir.resolve("week-$start.db")

    /** Existing week starts, newest first. */
    fun weeks(): List<LocalDate> =
        dir
            .listDirectoryEntries("week-*.db")
            .mapNotNull { file ->
                try {
                    LocalDate.parse(file.name.removePrefix("week-").removeSuffix(".db"))
                } catch (_: DateTimeParseException) {
                    null
                }
            }.sortedDescending()

    /** Week files and their sizes on disk (main file plus WAL), newest first. */
    fun files(): List<Pair<String, Long>> =
        weeks().map { start ->
            val main = path(start)
            val wal = main.resolveSibling("${main.name}-wal")
            main.name to (main.fileSize() + (if (Files.exists(wal)) wal.fileSize() else 0L))
        }

    /** Opens [start] for writing, creating it when missing. A corrupt file is moved aside and recreated. */
    @Synchronized
    fun forWrite(start: LocalDate): WeekFile =
        open[start] ?: try {
            WeekFile(start, path(start))
        } catch (error: SQLException) {
            if (!isCorrupt(error)) throw error
            quarantine(start, error)
            WeekFile(start, path(start))
        }.also { open[start] = it }

    /** Runs [block] against an existing week, or returns null when that week has no file or cannot be opened. */
    fun <T> read(
        start: LocalDate,
        block: (java.sql.Connection) -> T,
    ): T? {
        repeat(2) {
            val week = readable(start) ?: return null
            try {
                return week.read(block)
            } catch (_: WeekClosedException) {
                // Closed by the idle sweep between lookup and use; reopen once.
            }
        }
        return null
    }

    @Synchronized
    private fun readable(start: LocalDate): WeekFile? {
        open[start]?.let { return it }
        if (!Files.exists(path(start))) return null
        return try {
            WeekFile(start, path(start)).also { open[start] = it }
        } catch (error: SQLException) {
            if (isCorrupt(error)) quarantine(start, error) else println("[Logger] cannot open ${path(start)}: $error")
            null
        }
    }

    @Synchronized
    fun openWeeks(): List<WeekFile> = open.values.toList()

    /** Writer thread only: closes weeks other than the current and previous one after [idleMinutes] unused. */
    fun closeIdle(
        now: Long,
        idleMinutes: Long,
    ) {
        val current = weekOf(now)
        val keep = setOf(current, current.minusWeeks(1))
        val cutoff = System.nanoTime() - TimeUnit.MINUTES.toNanos(idleMinutes)
        val idle =
            synchronized(this) {
                open.values.filter { it.start !in keep && it.lastUsed < cutoff }.onEach { open.remove(it.start) }
            }
        idle.forEach { week -> runCatching(week::close).onFailure { println("[Logger] closing ${week.path}: $it") } }
    }

    /** Writer thread only: deletes every week that ended at or before [before]. Returns the deleted starts. */
    fun deleteBefore(before: Long): List<LocalDate> =
        weeks().filter { start -> startMillis(start.plusWeeks(1)) <= before }.filter { start ->
            synchronized(this) { open.remove(start) }?.let { runCatching(it::close) }
            val main = path(start)
            val deleted =
                runCatching {
                    main.resolveSibling("${main.name}-wal").deleteIfExists()
                    main.resolveSibling("${main.name}-shm").deleteIfExists()
                    main.deleteIfExists()
                }
            deleted.exceptionOrNull()?.let { println("[Logger] could not delete $main, retrying next purge: $it") }
            deleted.isSuccess
        }

    /** Writer thread only. */
    @Synchronized
    override fun close() {
        open.values.forEach { week -> runCatching(week::close).onFailure { println("[Logger] closing ${week.path}: $it") } }
        open.clear()
    }

    /** Writer thread only: closes an open week that turned corrupt and moves its files aside. */
    fun quarantineOpen(
        start: LocalDate,
        error: SQLException,
    ) {
        synchronized(this) { open.remove(start) }?.let { runCatching(it::close) }
        synchronized(this) { quarantine(start, error) }
    }

    private fun quarantine(
        start: LocalDate,
        error: SQLException,
    ) {
        val main = path(start)
        val target = main.resolveSibling("${main.name}.${System.currentTimeMillis()}.corrupt")
        println("[Logger] WARNING: $main is corrupt ($error); moving it to ${target.name}")
        Files.move(main, target, StandardCopyOption.REPLACE_EXISTING)
        for (suffix in listOf("-wal", "-shm")) {
            val side = main.resolveSibling(main.name + suffix)
            if (Files.exists(side)) Files.move(side, target.resolveSibling(target.name + suffix), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        fun weekOf(ts: Long): LocalDate =
            Instant
                .ofEpochMilli(ts)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

        fun startMillis(start: LocalDate): Long = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        /** SQLITE_CORRUPT (11) and SQLITE_NOTADB (26), including extended codes. */
        fun isCorrupt(error: SQLException): Boolean = (error.errorCode and 0xFF) in setOf(11, 26)
    }
}
