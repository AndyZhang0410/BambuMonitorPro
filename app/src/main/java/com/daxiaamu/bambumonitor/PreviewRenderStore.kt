package com.daxiaamu.bambumonitor

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

// Keeps one Filament engine alive across page changes. All GPU calls stay on
// one worker; returning to the same model reuses its geometry and buffers.
internal class PreviewRenderStore(context:Context){
    private val app=context.applicationContext
    private val worker=Executors.newSingleThreadExecutor{r->Thread(r,"PlatePreviewCache")}
        .asCoroutineDispatcher()
    private var active:PrintModel?=null
    private var renderer:PlateRenderer?=null
    private val lock=Any()

    suspend fun reset()=withContext(worker){synchronized(lock){
        renderer?.close();renderer=null;active=null
    }}

    suspend fun render(model:PrintModel,palette:IntArray,w:Int,h:Int,angle:ViewAngle,level:Int,
        zoom:Float,fit:Int,job:Job?):Bitmap?=withContext(worker){
        try{synchronized(lock){
            if(active!==model){
                renderer?.close();renderer=null;active=model
                val shader=app.assets.open("filament/spool.filamat").use{it.readBytes()}
                val created=PlateRenderer(app,model,palette)
                try{created.configure(shader);renderer=created}
                catch(e:Throwable){created.close();active=null;throw e}
            }
            renderer?.frame(w,h,angle,level,zoom,fit,job)
        }}catch(e:CancellationException){throw e}catch(_:Exception){null}
    }
}
