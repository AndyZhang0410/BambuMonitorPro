package com.daxiaamu.bambumonitor

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.Closeable

// All Filament calls, including shutdown, run on the same preview worker.
internal class PlateRenderer(private val context:Context,private val model:PrintModel,private val colors:IntArray):Closeable {
    private var gpu:FilamentPreview?=null

    fun configure(shader:ByteArray){
        val am=context.getSystemService(ActivityManager::class.java) ?: throw DeviceError("无法读取设备预览能力")
        if((am.deviceConfigurationInfo?.reqGlEsVersion?:0)<0x30000 || am.isLowRamDevice)
            throw DeviceError("设备不支持 3D 预览")
        val active=FilamentPreview.open(PreviewRuntime.limits.vertexBytes)
        gpu=active
        active.configure(model.paths,colors,shader)
    }

    // A null frame tells the UI to keep the embedded plate image, if present.
    fun frame(w:Int,h:Int,angle:ViewAngle,level:Int,zoom:Float,fit:Int,job:Job?):Bitmap? {
        job?.ensureActive()
        try{
            val active=gpu?:run{
                FilamentPreview.open(PreviewRuntime.limits.vertexBytes).also{gpu=it}
            }
            return active.render(w,h,angle.yaw,angle.pitch,level,zoom,fit,job)
        }catch(e:CancellationException){throw e}
        catch(e:LinkageError){Log.w("PlateRenderer","Filament unavailable",e)}
        catch(e:Exception){Log.w("PlateRenderer","Cannot draw plate",e)}
        return null
    }

    override fun close(){
        val active=gpu
        gpu=null
        active?.close()
    }
}
