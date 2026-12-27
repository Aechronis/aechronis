package net.aechronis.viaversion

import com.viaversion.viaversion.api.type.Types
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.ByteToMessageDecoder
import io.netty.handler.codec.MessageToByteEncoder
import io.netty.handler.codec.MessageToMessageCodec
import io.netty.handler.codec.MessageToMessageEncoder
import net.minestom.server.network.ConnectionState
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher

/** Minecraft framing and transport only; all protocol mappings live in the Via dependencies. */
internal object MinecraftWireCodec {
    // Setting up a zlib stream costs more than compressing a small packet with it. Codecs run on
    // their channel's event loop, so one stream of each kind per thread serves every connection.
    private val deflater = ThreadLocal.withInitial(::Deflater)
    private val inflater = ThreadLocal.withInitial(::Inflater)

    class FrameDecoder(
        private val limit: () -> Int,
    ) : ByteToMessageDecoder() {
        override fun decode(
            ctx: ChannelHandlerContext,
            input: ByteBuf,
            output: MutableList<Any>,
        ) {
            input.markReaderIndex()
            var length = 0
            for (i in 0 until 3) {
                if (!input.isReadable) {
                    input.resetReaderIndex()
                    return
                }
                val next = input.readUnsignedByte().toInt()
                length = length or ((next and 127) shl (7 * i))
                if (next and 128 == 0) {
                    require(length > 0 && length <= limit()) { "Invalid packet length: $length" }
                    if (input.readableBytes() < length) {
                        input.resetReaderIndex()
                        return
                    }
                    output.add(input.readRetainedSlice(length))
                    return
                }
            }
            throw IllegalArgumentException("Packet length exceeds three bytes")
        }
    }

    class FrameEncoder : MessageToByteEncoder<ByteBuf>() {
        override fun encode(
            ctx: ChannelHandlerContext,
            input: ByteBuf,
            output: ByteBuf,
        ) {
            val length = input.readableBytes()
            require(length > 0 && length < (1 shl 21)) { "Invalid outgoing packet length: $length" }
            Types.VAR_INT.writePrimitive(output, length)
            output.writeBytes(input)
        }
    }

    fun decompress(
        input: ByteBuf,
        limit: Int,
    ): ByteBuf {
        val length = Types.VAR_INT.readPrimitive(input)
        if (length == 0) return input.readRetainedSlice(input.readableBytes())
        require(length in 0..limit) { "Invalid decompressed packet length: $length" }
        val compressed = ByteArray(input.readableBytes())
        input.readBytes(compressed)
        val expanded = ByteArray(length)
        val inflater = inflater.get()
        try {
            inflater.setInput(compressed)
            val written = inflater.inflate(expanded)
            require(written == length && inflater.finished() && inflater.remaining == 0) { "Invalid compressed packet" }
            return Unpooled.wrappedBuffer(expanded)
        } finally {
            inflater.reset()
        }
    }

    /**
     * Compression is agreed during login but only starts after it, in each direction separately:
     * outgoing after the login success packet, incoming after the client's acknowledgement of it.
     * Used only on the event loop.
     */
    class Compression : MessageToMessageEncoder<ByteBuf>() {
        private var threshold = -1
        private var outgoing = false

        fun agree(threshold: Int) {
            check(this.threshold < 0) { "Compression already agreed" }
            this.threshold = threshold
        }

        fun loginSucceeded() {
            outgoing = threshold >= 0
        }

        /** Opens a frame the client sent in [state]; the caller still owns [frame]. */
        fun open(
            frame: ByteBuf,
            state: ConnectionState,
            limit: Int,
        ): ByteBuf = if (threshold < 0 || state == ConnectionState.LOGIN) frame.retain() else decompress(frame, limit)

        override fun encode(
            ctx: ChannelHandlerContext,
            input: ByteBuf,
            output: MutableList<Any>,
        ) {
            if (!outgoing) {
                output.add(input.retain())
                return
            }
            val result = ctx.alloc().buffer()
            try {
                if (input.readableBytes() < threshold) {
                    Types.VAR_INT.writePrimitive(result, 0)
                    result.writeBytes(input)
                } else {
                    val bytes = ByteArray(input.readableBytes())
                    input.readBytes(bytes)
                    Types.VAR_INT.writePrimitive(result, bytes.size)
                    val deflater = deflater.get()
                    try {
                        deflater.setInput(bytes)
                        deflater.finish()
                        val block = ByteArray(8192)
                        while (!deflater.finished()) result.writeBytes(block, 0, deflater.deflate(block))
                    } finally {
                        deflater.reset()
                    }
                }
                output.add(result.retain())
            } finally {
                result.release()
            }
        }
    }

    class Encryption(
        private val encrypt: Cipher,
        private val decrypt: Cipher,
    ) : MessageToMessageCodec<ByteBuf, ByteBuf>() {
        private fun apply(
            cipher: Cipher,
            input: ByteBuf,
        ): ByteBuf {
            val bytes = ByteArray(input.readableBytes())
            input.readBytes(bytes)
            return Unpooled.wrappedBuffer(cipher.update(bytes))
        }

        override fun decode(
            ctx: ChannelHandlerContext,
            input: ByteBuf,
            output: MutableList<Any>,
        ) {
            output.add(apply(decrypt, input))
        }

        override fun encode(
            ctx: ChannelHandlerContext,
            input: ByteBuf,
            output: MutableList<Any>,
        ) {
            output.add(apply(encrypt, input))
        }
    }
}
