package com.daxiaamu.bambumonitor

import java.io.InputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

/** One synchronous parse on the preview worker, with cancellation between blocks. */
internal class NativePath(private val input:InputStream, private val job:Job?) {
    companion object {
        val available by lazy {
            try {
                System.loadLibrary("bambu_path")
                true
            } catch (_: UnsatisfiedLinkError) { false }
        }
    }

    private var bytes=0L
    @Suppress("unused") // Called by bridge.c.
    private fun readBlock(block:ByteArray):Int {
        job?.ensureActive()
        val n=input.read(block)
        if(n>0)bytes+=n
        if(bytes>PREVIEW_BYTES)throw DeviceError("切片过大")
        return n
    }

    private external fun decode(limit:Int,bounds:DoubleArray,layers:IntArray):ShortArray?

    fun build():PrintModel? {
        val bounds=DoubleArray(7)
        val layers=IntArray(10001)
        val packed=decode(Extrusions.segmentLimit(),bounds,layers) ?: return null
        job?.ensureActive()
        val path=Extrusions.decoded(packed,bounds)
        return PrintModel(path,IntArray(layers[0]){path.relativeZ(layers[it+1])})
    }
}
