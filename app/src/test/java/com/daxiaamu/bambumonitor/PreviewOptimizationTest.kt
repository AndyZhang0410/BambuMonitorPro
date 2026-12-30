package com.daxiaamu.bambumonitor

import org.junit.Test
import org.junit.Assert.*
import java.io.File
import kotlin.io.path.createTempDirectory

class PreviewOptimizationTest {
    private fun model(seed:Int=0,count:Int=64):PrintModel{
        val paths=Extrusions.allocate(count)!!
        repeat(count){i->val y=seed+(i%2);paths.add(i.toDouble(),y.toDouble(),i+1.0,y.toDouble(),1.0,.4,.2,0)}
        return PrintModel(paths,intArrayOf(0))
    }

    @Test fun dynamicBudgetUsesAppHeapNotPhysicalRam(){
        val normal=PreviewBudget.limits(256,512,false,false)
        val enhanced=PreviewBudget.limits(256,512,false,true)
        assertTrue(enhanced.segments>normal.segments)
        assertTrue(enhanced.vertexBytes>normal.vertexBytes)
        assertEquals(1_000_000,PreviewBudget.limits(128,256,true,false).segments)
        assertEquals(12_000_000,PreviewBudget.limits(512,1024,false,true).segments)
    }

    @Test fun collinearMovesBecomeOnePrism(){
        val paths=Extrusions.allocate(8)!!
        paths.add(0.0,0.0,1.0,0.0,1.0,.4,.2,0)
        paths.add(1.0,0.0,2.0,0.0,1.0,.4,.2,0)
        paths.add(2.0,0.0,3.0,0.0,1.0,.4,.2,0)
        assertEquals(1,paths.geometry().count)
    }

    @Test fun geometryResetRestoresUncompactedCount(){
        val mesh=model().paths.geometry()
        val before=mesh.count
        mesh.compact(mesh.count-1)
        mesh.reset()
        assertEquals(before,mesh.count)
    }

    @Test fun persistentCacheRoundTripAndEviction(){
        val dir=createTempDirectory("preview-cache").toFile()
        try{
            val cache=PreviewCache(dir,64*1024)
            val cache2=PreviewCache(dir,64*1024)
            val first=model(1)
            cache.rememberDisk("first",first)
            val loaded=cache2.disk("first")
            assertNotNull(loaded)
            assertEquals(first.paths.levels,loaded!!.paths.levels)
            assertEquals(first.paths.geometry().count,loaded.paths.geometry().count)
            val tiny=PreviewCache(dir,76*1024)
            tiny.rememberDisk("second",model(2,3500))
            assertNull(tiny.disk("first"))
            assertNotNull(tiny.disk("second"))
        }finally{dir.deleteRecursively()}
    }

    @Test fun sliceCacheRoundTrip(){
        val dir=createTempDirectory("slice-cache").toFile()
        try{
            val source=File(dir,"source").apply{writeBytes(ByteArray(2048){it.toByte()})}
            val cache=PreviewCache(dir,1024*1024)
            cache.rememberSlice("slice",source,source.length())
            val restored=PreviewCache(dir,1024*1024).slice("slice")
            assertNotNull(restored)
            assertArrayEquals(source.readBytes(),restored!!.readBytes())
        }finally{dir.deleteRecursively()}
    }

    @Test fun memoryCacheKeepsThumbnailAndClearsTransientIssue(){
        val dir=createTempDirectory("preview-memory").toFile()
        try{
            val cache=PreviewCache(dir,1024*1024)
            val plate=Plate(1,thumb=byteArrayOf(1,2,3))
            val preview=ModelPreview(plate,model()).also{it.issue="temporary"}
            cache.remember("key",preview)
            val restored=cache.memory("key")!!
            assertSame(plate,restored.plate)
            assertNull(restored.issue)
            assertTrue(restored.interactive)
        }finally{dir.deleteRecursively()}
    }
}
