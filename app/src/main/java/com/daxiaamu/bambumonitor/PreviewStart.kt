package com.daxiaamu.bambumonitor

import android.content.Context
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import java.io.Closeable
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal val LocalPreviewStart=staticCompositionLocalOf<PreviewStart?>{null}

// A one-use worker. Its queue serializes warm-up, ownership transfer and destruction.
// The UI thread only hands out the worker and never waits on a GPU fence.
private class PreviewThread:Closeable {
    private val queue=Executors.newSingleThreadExecutor{Thread(it,"PlatePreview")}
    val dispatcher=queue.asCoroutineDispatcher()
    private var gpu:FilamentPreview?=null
    fun prepare(context:Context)=queue.execute {
        try{
            val active=PlateRenderer.create(context,PreviewOptions.default)?:return@execute
            try{active.prime()}catch(t:Throwable){active.close();throw t}
            gpu=active
        }catch(e:LinkageError){Log.w("PlatePreview","Warmup unavailable",e)}
        catch(e:Exception){Log.w("PlatePreview","Warmup skipped",e)}
    }
    fun take()=gpu.also{gpu=null}
    override fun close(){
        queue.execute{take()?.close()}
        dispatcher.close()
    }
}

internal class PreviewStart {
    private var pending:PreviewThread?=null
    fun prepare(context:Context){
        if(pending==null)pending=PreviewThread().also{it.prepare(context)}
    }
    fun discard(){
        pending?.close()
        pending=null
    }
    suspend fun render(context:Context,model:PrintModel,palette:IntArray,options:PreviewOptions,
        block:suspend CoroutineScope.(PlateRenderer)->Unit){
        val thread=if(options===PreviewOptions.default)pending.also{pending=null} else null
        (thread?:PreviewThread()).use{worker->
            withContext(worker.dispatcher){
                PlateRenderer(context,model,palette,options,worker.take()).use{block(it)}
            }
        }
    }
}

@Composable internal fun rememberPreviewStart(key:Any?,loading:Boolean):PreviewStart? {
    if(key==null)return null
    val context=LocalContext.current.applicationContext
    val slot=remember(key){PreviewStart()}
    val cache=rememberPreviewCache(true)
    DisposableEffect(slot){onDispose{slot.discard()}}
    LaunchedEffect(slot,cache.visible,loading){
        if(!cache.visible)slot.discard()
        else if(loading)slot.prepare(context)
    }
    LaunchedEffect(slot,loading){
        // Allow the first real frame to claim the worker, even if a TextureView
        // is still being attached. Failed downloads also release their workers.
        withTimeoutOrNull(if(loading)15000L else 1500L){cache.trims.first()}
        slot.discard()
    }
    return slot
}
