package com.cameratesy.probe

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A read-back that doesn't make the CPU wait: [start] has the GPU copy the pixels into a buffer of its own once it gets
 * there, [take] collects them when that has happened. (A plain glReadPixels stops the thread until everything queued
 * before it is drawn.) GL thread only; one read at a time.
 */
class GlRead {
    private var pbo = 0; private var size = 0; private var fence = 0L; private var bytes = 0
    /** A read was started and not collected yet. */
    val busy get() = fence != 0L

    fun start(fbo: Int, w: Int, h: Int, type: Int) {
        if (busy) { glDeleteSync(fence); fence = 0L }
        bytes = w * h * (if (type == GL_FLOAT) 16 else 4)
        if (pbo == 0) { val b = IntArray(1); glGenBuffers(1, b, 0); pbo = b[0] }
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo)
        if (size != bytes) { glBufferData(GL_PIXEL_PACK_BUFFER, bytes, null, GL_STREAM_READ); size = bytes }
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glReadPixels(0, 0, w, h, GL_RGBA, type, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
    }

    /** The pixels, given to [use] (valid only inside it), if they are there within [waitNs]; null if not yet. */
    fun <T> take(waitNs: Long = 0L, use: (ByteBuffer) -> T): T? {
        if (!busy) return null
        val s = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, waitNs)
        if (s == GL_TIMEOUT_EXPIRED) return null
        glDeleteSync(fence); fence = 0L
        if (s == GL_WAIT_FAILED) return null
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo)
        try {
            val m = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, bytes, GL_MAP_READ_BIT) as? ByteBuffer ?: return null
            return try { use(m.order(ByteOrder.nativeOrder())) } finally { glUnmapBuffer(GL_PIXEL_PACK_BUFFER) }
        } finally { glBindBuffer(GL_PIXEL_PACK_BUFFER, 0) }
    }
}
