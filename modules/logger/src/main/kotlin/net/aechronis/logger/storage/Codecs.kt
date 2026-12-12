package net.aechronis.logger.storage

import net.aechronis.logger.utils.ItemCodec
import net.aechronis.utils.ItemOrigin
import net.minestom.server.item.ItemStack
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

internal object Codecs {
    private const val CHUNK_OFFSET = 1 shl 21
    private const val DEFLATE_OVER = 256
    private const val RAW: Byte = 0
    private const val DEFLATED: Byte = 1

    /**
     * Packs chunk coordinates into one non-negative integer (22 bits per axis, offset so values stay small varints).
     * Covers ±2M chunks, past the 30M-block world border.
     */
    fun chunk(
        chunkX: Int,
        chunkZ: Int,
    ): Long = ((chunkX + CHUNK_OFFSET).toLong() shl 22) or (chunkZ + CHUNK_OFFSET).toLong()

    fun chunkOf(
        x: Int,
        z: Int,
    ): Long = chunk(x shr 4, z shr 4)

    /** One header byte (raw or deflated), then the payload. Blobs over 256 B are deflated. */
    fun pack(bytes: ByteArray?): ByteArray? {
        if (bytes == null) return null
        if (bytes.size <= DEFLATE_OVER) return byteArrayOf(RAW) + bytes
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream(bytes.size / 2 + 1)
            out.write(DEFLATED.toInt())
            val buffer = ByteArray(4096)
            while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    fun unpack(packed: ByteArray?): ByteArray? {
        if (packed == null || packed.isEmpty()) return null
        if (packed[0] == RAW) return packed.copyOfRange(1, packed.size)
        val inflater = Inflater()
        try {
            inflater.setInput(packed, 1, packed.size - 1)
            val out = ByteArrayOutputStream(packed.size * 3)
            val buffer = ByteArray(4096)
            while (!inflater.finished()) {
                val read = inflater.inflate(buffer)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) error("truncated deflated blob")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    /**
     * Count-normalized item NBT without the origin mark: the dictionary key for an item, independent of stack
     * size. The mark is stored in the row's `tainted` column instead, so marked stacks don't split entries.
     */
    fun itemKey(item: ItemStack): ByteArray = ItemCodec.encodeItem(ItemOrigin.strip(item.withAmount(1)))
}
