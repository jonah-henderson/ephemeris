package co.voik.ephemeris.client

import com.mojang.blaze3d.buffers.Std140Builder
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import net.minecraft.client.renderer.DynamicGpuDataStorage
import net.minecraft.client.renderer.DynamicGpuDataStorageMapped
import java.nio.ByteBuffer

/**
 * A uniform block of [bytes] written afresh for each draw, however many a frame makes: one sky may be drawn several times
 * in a frame, for the player and for every mirror and panel it is seen in. A ring turned once a draw would come back round
 * to a buffer the same frame had written, which the GPU refuses to wait on; vanilla's storage grows instead.
 */
internal class UniformsPerDraw(label: String, bytes: Int) {

    private class Block(private val fill: (Std140Builder) -> Unit) : DynamicGpuDataStorage.DynamicGpuData {
        override fun write(buffer: ByteBuffer) = fill(Std140Builder.intoBuffer(buffer))
    }

    private val storage by lazy { DynamicGpuDataStorageMapped<Block>(label, bytes, GpuBuffer.USAGE_UNIFORM, DRAWS_AT_FIRST) }
    private var isWrittenThisFrame = false

    /** A block [fill]ed for one draw, good until the frame ends. Outside any pass, since it may make a buffer. */
    fun write(fill: (Std140Builder) -> Unit): GpuBufferSlice {
        isWrittenThisFrame = true
        return storage.writeData(Block(fill))
    }

    /** Once a frame, outside any pass. */
    fun endFrame() {
        if (!isWrittenThisFrame) return
        isWrittenThisFrame = false
        storage.endFrame()
    }

    private companion object {
        const val DRAWS_AT_FIRST = 4
    }
}
