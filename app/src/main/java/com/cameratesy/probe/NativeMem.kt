package com.cameratesy.probe

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Big pixel buffers OUTSIDE the Java heap. On Android, ByteBuffer.allocateDirect is not native memory: ART backs it
 * with a non-movable Java byte[] (capacity + 7 for alignment), so a 12 MP half-float frame (4080 x 3060 x 8 bytes)
 * is a 99,878,407-byte array on the 512 MB heap - the "Failed to allocate a 99878419 byte allocation" OOM once the last
 * shot's editor still held memory. android.os.SharedMemory maps anonymous shared memory (memfd / ashmem) instead:
 * native, outside the heap limit. The fd is closed at once; the mapping stays valid until [free] (or GC).
 */
object NativeMem {
    fun alloc(bytes: Int, name: String = "camraw"): ByteBuffer {
        require(bytes > 0)
        return try {
            val sm = android.os.SharedMemory.create(name, bytes)
            try { sm.mapReadWrite().order(ByteOrder.nativeOrder()) } finally { sm.close() }
        } catch (e: OutOfMemoryError) { throw e }
        catch (t: Throwable) {
            // JVM unit tests (no SharedMemory) - and a last resort on a device
            ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        }
    }

    /** Unmap now rather than at GC (no-op for a heap-backed fallback buffer). */
    fun free(b: ByteBuffer?) {
        if (b == null) return
        try { android.os.SharedMemory.unmap(b) } catch (_: Throwable) {}
    }
}
