package com.daxiaamu.bambumonitor

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.Closeable

// The comparison build can select a second driver and record CPU submission
// times. Normal previews use the broadly supported OpenGL material.
internal class PreviewOptions(val vulkan:Boolean=false,val blocks:Boolean=true,
    val measure:((Int,Boolean,Boolean,Int,Int,Long)->Unit)?=null){
    companion object { val default=PreviewOptions() }
}

// All Filament calls, including shutdown, run on the same preview worker.
internal class PlateRenderer(private val context:Context,private val model:PrintModel,private val colors:IntArray,
    private val options:PreviewOptions=PreviewOptions.default,private var prepared:FilamentPreview?=null):Closeable {
    var load:ModelLoad?=null
    private var gpu:FilamentPreview?=null

    companion object {
        fun create(context:Context,options:PreviewOptions):FilamentPreview? {
            val am=context.getSystemService(ActivityManager::class.java)?:return null
            if((am.deviceConfigurationInfo?.reqGlEsVersion?:0)<0x30000 || am.isLowRamDevice)return null
            val budget=(am.memoryClass/4).coerceIn(12,96)*1024*1024
            val shader=context.assets.open(if(options.vulkan)"spool-vk.filamat" else "filament/spool.filamat").use{it.readBytes()}
            val engine=FilamentPreview.open(budget,options.vulkan)
            try{engine.initialize(shader)}catch(t:Throwable){engine.close();throw t}
            return engine
        }
    }

    fun open():FilamentPreview? {
        gpu?.let{return it}
        val active=prepared?:create(context,options)?:return null
        prepared=null
        gpu=active
        active.setModel(model.paths,colors,if(options.blocks)model.layerTop else IntArray(0))
        active.load=load
        return active
    }

    // A null frame tells the UI to keep the embedded plate image, if present.
    fun frame(w:Int,h:Int,angle:ViewAngle,level:Int,zoom:Float,fit:Int,job:Job?):Bitmap? {
        job?.ensureActive()
        try{
            val active=open()?:return null
            return active.render(w,h,angle.yaw,angle.pitch,level,zoom,fit,job)
        }catch(e:CancellationException){throw e}
        catch(e:LinkageError){Log.w("PlateRenderer","Filament unavailable",e)}
        catch(e:Exception){Log.w("PlateRenderer","Cannot draw plate",e)}
        return null
    }

    override fun close(){
        val active=gpu?:prepared
        prepared=null
        gpu=null
        active?.close()
    }
}
