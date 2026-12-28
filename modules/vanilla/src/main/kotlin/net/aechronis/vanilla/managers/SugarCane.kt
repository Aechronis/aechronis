package net.aechronis.vanilla.managers

import net.aechronis.server.Server
import net.aechronis.server.modules.ModuleBlocks
import net.aechronis.server.modules.ModuleScheduler
import net.minestom.server.coordinate.BlockVec
import net.minestom.server.instance.Chunk
import net.minestom.server.instance.Instance
import net.minestom.server.instance.block.Block
import net.minestom.server.timer.TaskSchedule
import kotlin.math.exp
import kotlin.random.Random

/**
 * Grows sugar cane at the vanilla rate. The age lives in the block state, so cane that was already
 * on the map grows too and progress is saved with the world.
 *
 * Vanilla ticks 3 random blocks of every 4096-block section each game tick, so one block is ticked
 * on average once every 1365 game ticks. Sampling blocks like that is wasted on nearly every
 * section, so each chunk is instead visited once per 1360 game ticks and every cane in it gets a
 * random number of ticks that averages one.
 */
object SugarCane {
    private const val SWEEP_INTERVAL_TICKS = 20
    private const val SWEEP_GROUPS = 68
    private const val MAX_AGE = 15
    private const val MAX_HEIGHT = 3
    private val NO_TICKS_CHANCE = exp(-1.0)

    private val caneStates =
        Block.SUGAR_CANE
            .possibleStates()
            .map { it.stateId() }
            .toSet()
    private var group = 0

    fun init() {
        ModuleBlocks.registerPlacementRule(Block.SUGAR_CANE, ::SugarCanePlacementRule)

        ModuleScheduler
            .buildTask(::sweep)
            .repeat(TaskSchedule.tick(SWEEP_INTERVAL_TICKS))
            .schedule()
    }

    private fun sweep() {
        group = (group + 1) % SWEEP_GROUPS
        for (chunk in Server.instance.chunks) {
            if (Math.floorMod(chunk.chunkX * 31 + chunk.chunkZ, SWEEP_GROUPS) != group) continue
            // Growing marks a chunk modified, which would keep chunks nobody is near from unloading.
            if (chunk.isLoaded && chunk.viewers.isNotEmpty()) tickChunk(Server.instance, chunk)
        }
    }

    private fun tickChunk(
        instance: Instance,
        chunk: Chunk,
    ) {
        val canes = ArrayList<BlockVec>()
        chunk.sections.forEachIndexed { index, section ->
            val palette = section.blockPalette()
            if (caneStates.none(palette::any)) return@forEachIndexed
            val minY = (chunk.minSection + index) * Chunk.CHUNK_SECTION_SIZE
            palette.getAllPresent { x, y, z, state ->
                if (state in caneStates) {
                    canes += BlockVec(chunk.chunkX * Chunk.CHUNK_SIZE_X + x, minY + y, chunk.chunkZ * Chunk.CHUNK_SIZE_Z + z)
                }
            }
        }
        for (cane in canes) repeat(randomTickCount()) { randomTick(instance, cane) }
    }

    /** Poisson distributed with mean 1: how often vanilla would have picked one block since the last visit. */
    private fun randomTickCount(): Int {
        var count = 0
        var product = Random.nextDouble()
        while (product > NO_TICKS_CHANCE) {
            count++
            product *= Random.nextDouble()
        }
        return count
    }

    private fun randomTick(
        instance: Instance,
        pos: BlockVec,
    ) {
        val cane = instance.getBlock(pos)
        if (!cane.compare(Block.SUGAR_CANE)) return
        val above = pos.add(0, 1, 0)
        if (above.blockY() >= instance.cachedDimensionType.maxY() || !instance.getBlock(above).air()) return
        if ((1 until MAX_HEIGHT).all { instance.getBlock(pos.sub(0, it, 0)).compare(Block.SUGAR_CANE) }) return

        val age = cane.getProperty("age")?.toIntOrNull() ?: 0
        if (age < MAX_AGE) {
            instance.setBlock(pos, cane.withProperty("age", (age + 1).toString()))
            return
        }
        instance.setBlock(pos, Block.SUGAR_CANE, false)
        // Placed last: this updates the cane below, which breaks if its water is gone. Writing that
        // cane afterwards would bring it back on top of the item it dropped.
        instance.setBlock(above, Block.SUGAR_CANE)
    }
}
