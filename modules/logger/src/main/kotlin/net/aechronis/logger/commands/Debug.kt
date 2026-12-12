package net.aechronis.logger.commands

import net.aechronis.logger.Logger
import net.aechronis.logger.model.Actor
import net.aechronis.logger.model.Area
import net.aechronis.logger.model.BlockAction
import net.aechronis.logger.model.BlockChange
import net.aechronis.logger.model.LogQuery
import net.aechronis.logger.storage.QueryShape
import net.aechronis.utils.Command
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.minestom.server.command.CommandSender
import net.minestom.server.command.builder.arguments.ArgumentType
import net.minestom.server.instance.block.Block
import java.util.Locale
import java.util.Random
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Dev-only benchmark tools; registered only when `aechronis.dev.offlineAuth=true`. */
class Debug : Command("debug", "logger.debug") {
    init {
        val rows = ArgumentType.Long("rows").min(1L)
        val days = ArgumentType.Integer("days").between(1, 60)
        addSenderSyntax({ sender, context -> seed(sender, context.get(rows), 30) }, ArgumentType.Literal("seed"), rows)
        addSenderSyntax({ sender, context -> seed(sender, context.get(rows), context.get(days)) }, ArgumentType.Literal("seed"), rows, days)
        addSenderSyntax({ sender, _ -> background(sender, "bench") { bench(sender) } }, ArgumentType.Literal("bench"))
    }

    private fun seed(
        sender: CommandSender,
        rows: Long,
        days: Int,
    ) = background(sender, "seed") {
        val random = Random(SEED)
        val states = Block.values().take(STATE_COUNT)
        val span = TimeUnit.DAYS.toMillis(days.toLong())
        val start = System.currentTimeMillis() - span
        val began = System.nanoTime()
        // Like a live server: ~50 players online at once, each building at one site for a while.
        val sessions = Array(ONLINE) { Session.next(random) }
        for (i in 0 until rows) {
            val slot = random.nextInt(ONLINE)
            val session = sessions[slot].takeIf { it.remaining-- > 0 } ?: Session.next(random).also { sessions[slot] = it }
            val user = session.user
            val (bx, by, bz) = session.base
            val x = bx + (random.nextGaussian() * 12).toInt()
            val y = (by + (random.nextGaussian() * 4).toInt()).coerceIn(-64, 319)
            val z = bz + (random.nextGaussian() * 12).toInt()
            val block = states[random.nextInt(states.size)]
            val ts = start + span * i / rows
            val event =
                if (random.nextBoolean()) {
                    BlockChange(ts, user, x, y, z, block, Block.AIR, BlockAction.BREAK)
                } else {
                    BlockChange(ts, user, x, y, z, Block.AIR, block, BlockAction.PLACE)
                }
            Logger.store.recordBlocking(event)
            if ((i + 1) % 5_000_000 == 0L) sender.sendMessage(Component.text("[Logger] seeded ${i + 1}/$rows", NamedTextColor.GRAY))
        }
        Logger.store.flush().join()
        val seconds = (System.nanoTime() - began) / 1e9
        sender.sendMessage(
            Component.text(
                String.format(Locale.ROOT, "[Logger] seeded %d rows in %.1f s (%.0f rows/s)", rows, seconds, rows / seconds),
                NamedTextColor.GREEN,
            ),
        )
    }

    /** Runs each plan benchmark shape: first (cold) time, median of 5 warm runs, result size and query plan. */
    private fun bench(sender: CommandSender) {
        val now = System.currentTimeMillis()
        val (bx, by, bz) = BASES[0]
        val week = now - TimeUnit.DAYS.toMillis(7)
        val month = now - TimeUnit.DAYS.toMillis(30)
        val hot = listOf(USERS[0].name)
        val stone = listOf("minecraft:stone")
        val near = LogQuery(area = Area.around(bx, by, bz, 10), since = week)
        val shapes =
            listOf(
                Triple("inspector", LogQuery(area = Area.block(bx, by, bz)), QueryShape.ROWS),
                Triple("r:10 t:7d", near, QueryShape.ROWS),
                Triple("u:hot t:30d", LogQuery(users = hot, since = month), QueryShape.ROWS),
                Triple("u:rare t:30d", LogQuery(users = listOf(USERS[USERS.size - 1].name), since = month), QueryShape.ROWS),
                Triple("t:10m", LogQuery(since = now - TimeUnit.MINUTES.toMillis(10)), QueryShape.ROWS),
                Triple("b:stone t:7d", LogQuery(include = stone, since = week), QueryShape.ROWS),
                Triple("a:-block e:stone r:10", near.copy(since = null, actions = setOf("-block"), exclude = stone), QueryShape.ROWS),
                Triple("cr:2 t:7d", LogQuery(area = Area.chunks(bx, bz, 2), since = week), QueryShape.ROWS),
                Triple("u:hot t:30d #count", LogQuery(users = hot, since = month), QueryShape.COUNT),
                Triple("r:10 t:7d #sum", near, QueryShape.SUM),
                Triple("a:tainted t:30d", LogQuery(since = month, tainted = true), QueryShape.ROWS),
                Triple("a:tainted u:hot t:30d", LogQuery(users = hot, since = month, tainted = true), QueryShape.ROWS),
                Triple(
                    "a:tainted,+container t:30d",
                    LogQuery(since = month, tainted = true, actions = setOf("+container")),
                    QueryShape.ROWS,
                ),
                Triple(
                    "e:#staff t:10m",
                    LogQuery(since = now - TimeUnit.MINUTES.toMillis(10), excludeUsers = listOf("#staff")),
                    QueryShape.ROWS,
                ),
                Triple("u:#staff t:30d", LogQuery(users = listOf("#staff"), since = month), QueryShape.ROWS),
            )
        for ((name, query, shape) in shapes) {
            val times =
                (0..5).map {
                    val began = System.nanoTime()
                    val size =
                        when (shape) {
                            QueryShape.ROWS ->
                                Logger.store
                                    .query(query, CAP)
                                    .join()
                                    .size
                                    .toLong()
                            QueryShape.COUNT -> Logger.store.count(query).join()
                            QueryShape.SUM ->
                                Logger.store
                                    .sum(query)
                                    .join()
                                    .size
                                    .toLong()
                        }
                    (System.nanoTime() - began) / 1e6 to size
                }
            val median = times.drop(1).map { it.first }.sorted()[2]
            val line =
                String.format(
                    Locale.ROOT,
                    "%s: first %.1f ms, median %.1f ms, size %d",
                    name,
                    times[0].first,
                    median,
                    times[0].second,
                )
            sender.sendMessage(Component.text("[Logger] $line", NamedTextColor.YELLOW))
            Logger.store
                .explain(query, CAP, shape)
                .join()
                .forEach { sender.sendMessage(Component.text("    $it", NamedTextColor.GRAY)) }
        }
    }

    private fun background(
        sender: CommandSender,
        name: String,
        task: () -> Unit,
    ) {
        if (!running.compareAndSet(false, true)) {
            sender.sendMessage(Component.text("[Logger] a debug task is already running", NamedTextColor.RED))
            return
        }
        Thread.ofPlatform().name("logger-debug-$name").daemon(true).start {
            try {
                task()
            } catch (error: Throwable) {
                sender.sendMessage(Component.text("[Logger] $name failed: $error", NamedTextColor.RED))
                error.printStackTrace()
            } finally {
                running.set(false)
            }
        }
    }

    private class Session(
        val user: Actor,
        val base: Triple<Int, Int, Int>,
        var remaining: Int,
    ) {
        companion object {
            /** Squared uniform skews activity towards low user numbers, like a few very active players. */
            fun next(random: Random) =
                Session(
                    USERS[(random.nextDouble().let { it * it } * USERS.size).toInt()],
                    BASES[random.nextInt(BASES.size)],
                    200 + random.nextInt(1800),
                )
        }
    }

    private companion object {
        const val SEED = 42L
        const val ONLINE = 50
        const val STATE_COUNT = 400
        const val CAP = 2000
        val running = AtomicBoolean()
        val USERS = (0 until 500).map { Actor(UUID.nameUUIDFromBytes("seed-$it".toByteArray()), "Seed_$it") }

        /** 2000 build sites within ±5000 blocks; activity clusters around them. */
        val BASES =
            Random(SEED).let { random ->
                List(2000) { Triple(random.nextInt(10_000) - 5000, 40 + random.nextInt(60), random.nextInt(10_000) - 5000) }
            }
    }
}
