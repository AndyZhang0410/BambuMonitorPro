package com.daxiaamu.bambumonitor

import android.app.ActivityManager
import android.content.Context

// Budgets follow the heap Android actually grants to this process, not total RAM.
internal data class PreviewLimits(val segments:Int,val vertexBytes:Int,val heapReserve:Long,val cacheBytes:Long){
    val pathBytes get()=segments.toLong()*22
}

internal object PreviewBudget {
    const val BASE_SEGMENTS=1_500_000
    fun limits(memoryClass:Int,largeMemoryClass:Int,lowRam:Boolean,enhanced:Boolean):PreviewLimits{
        val heap=maxOf(memoryClass,if(enhanced)largeMemoryClass else 0).coerceAtLeast(32)
        if(lowRam && !enhanced)return PreviewLimits(1_000_000,16*1024*1024,48L*1024*1024,256L*1024*1024)
        val tier=when{
            enhanced && heap>=512 -> 4
            heap>=384 -> 3
            heap>=256 -> 2
            else -> 1
        }
        val segments=when(tier){1->BASE_SEGMENTS;2->3_000_000;3->6_000_000;else->12_000_000}
        val vertex=when(tier){1->64;2->128;3->192;else->384}
        val reserve=if(enhanced)64L else 48L
        val cache=when(tier){1->512L;2->1024L;3->1536L;else->2048L}
        return PreviewLimits(segments,vertex*1024*1024,reserve*1024*1024,cache*1024*1024)
    }
    fun from(context:Context,enhanced:Boolean):PreviewLimits{
        val am=context.getSystemService(ActivityManager::class.java)
        return limits(am?.memoryClass?:128,am?.largeMemoryClass?:256,am?.isLowRamDevice==true,enhanced)
    }
}

internal object PreviewRuntime {
    @Volatile var limits:PreviewLimits=PreviewBudget.limits(128,256,false,false)
    fun configure(context:Context,enhanced:Boolean){limits=PreviewBudget.from(context,enhanced)}
}
