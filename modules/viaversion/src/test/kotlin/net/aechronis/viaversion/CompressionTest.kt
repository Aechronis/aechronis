package net.aechronis.viaversion

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufUtil
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import net.minestom.server.network.ConnectionState
import kotlin.test.Test
import kotlin.test.assertContentEquals

class CompressionTest {
    private val packet = byteArrayOf(3, 1, 4)

    // Below the threshold, a compressed frame is the packet after a zero.
    private val framed = byteArrayOf(0, 3, 1, 4)

    private val compression = MinecraftWireCodec.Compression()
    private val channel = EmbeddedChannel(compression)

    private fun sent(): ByteArray {
        channel.writeOutbound(Unpooled.wrappedBuffer(packet))
        return ByteBufUtil.getBytes(channel.readOutbound<ByteBuf>())
    }

    private fun opened(
        bytes: ByteArray,
        state: ConnectionState,
    ) = ByteBufUtil.getBytes(compression.open(Unpooled.wrappedBuffer(bytes), state, 1024))

    @Test
    fun `starts after login in each direction`() {
        compression.agree(256)
        // The login success packet itself, and the acknowledgement of it, are not compressed.
        assertContentEquals(packet, sent())
        assertContentEquals(packet, opened(packet, ConnectionState.LOGIN))

        compression.loginSucceeded()
        assertContentEquals(framed, sent())
        assertContentEquals(packet, opened(packet, ConnectionState.LOGIN))
        assertContentEquals(packet, opened(framed, ConnectionState.CONFIGURATION))
    }

    @Test
    fun `stays off when it was not agreed`() {
        compression.loginSucceeded()
        assertContentEquals(packet, sent())
        assertContentEquals(packet, opened(packet, ConnectionState.PLAY))
    }

    @Test
    fun `packets over the threshold survive a round trip`() {
        val big = ByteArray(1000) { (it % 7).toByte() }
        compression.agree(256)
        compression.loginSucceeded()
        channel.writeOutbound(Unpooled.wrappedBuffer(big))
        assertContentEquals(big, opened(ByteBufUtil.getBytes(channel.readOutbound<ByteBuf>()), ConnectionState.PLAY))
    }
}
