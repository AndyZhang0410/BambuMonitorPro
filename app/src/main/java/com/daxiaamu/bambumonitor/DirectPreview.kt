package com.daxiaamu.bambumonitor

import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// The TextureView can disappear while the worker is uploading a large mesh.
// Keep the consumer alive until Filament has relinquished the native window.
private class Output(val texture:SurfaceTexture,w:Int,h:Int){
    // A previous worker may still be destroying its swap chain on a fast
    // pause/resume. Only one producer can own a TextureView at a time.
    val producer=Mutex()
    val surface=Surface(texture)
    var size by mutableStateOf(IntSize(w,h))
    private var users=1
    fun retain(){check(users>0);users++}
    fun release(){
        if(--users==0){
            surface.release()
            texture.release()
        }
    }
}

@Composable private fun ModelLayer(mod:Modifier,future:Boolean,onReady:()->Unit):Output? {
    var output by remember{mutableStateOf<Output?>(null)}
    val ready by rememberUpdatedState(onReady)
    AndroidView(modifier=mod,factory={context->
        TextureView(context).apply{
            isOpaque=false
            if(future)setLayerPaint(Paint().apply{colorFilter=FilamentPreview.futureFilter()})
            else contentDescription="三维打印模型"
            surfaceTextureListener=object:TextureView.SurfaceTextureListener{
                override fun onSurfaceTextureAvailable(st:SurfaceTexture,w:Int,h:Int){
                    output=Output(st,w,h)
                }
                override fun onSurfaceTextureSizeChanged(st:SurfaceTexture,w:Int,h:Int){
                    output?.size=IntSize(w,h)
                }
                override fun onSurfaceTextureUpdated(st:SurfaceTexture){ready()}
                override fun onSurfaceTextureDestroyed(st:SurfaceTexture):Boolean{
                    output?.release()
                    output=null
                    return false
                }
            }
        }
    })
    return output
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun DirectPreview(model:ModelPreview,print:PrintModel,cache:PreviewCache,options:PreviewOptions,mod:Modifier,
    request:()->ViewRequest,onReady:()->Unit,onFailure:()->Unit){
    val startup=LocalPreviewStart.current
    val context=LocalContext.current.applicationContext
    val current by rememberUpdatedState(request)
    val partial by remember(print){derivedStateOf(structuralEqualityPolicy()){current().level<print.lastLevel}}
    val back=if(partial)ModelLayer(mod,true,{}) else null
    val front=ModelLayer(mod,false,onReady)
    val visible=cache.visible && LocalPreviewActive.current
    val load=LocalModel.current?.takeIf{it.preview===model}?.load
    LaunchedEffect(model,front,back,partial,visible,options){
        if(!visible)return@LaunchedEffect
        if(front==null || partial && back==null)return@LaunchedEffect
        front.retain()
        back?.retain()
        try{
            front.producer.withLock{
                (startup?:PreviewStart()).render(context,print,model.palette,options){renderer->
                    renderer.load=load
                    var active:FilamentPreview?=null
                    var last:ViewRequest?=null
                    val frames=snapshotFlow{current() to front.size}.transformLatest{(v,size)->
                        if(size.width<16 || size.height<16)return@transformLatest
                        val previous=last
                        last=v
                        if(previous!=null && (v.angle!=previous.angle || v.zoom!=previous.zoom)){
                            emit(Triple(v,size,true))
                            delay(180)
                        }
                        emit(Triple(v,size,false))
                        delay(cache.idleMs(true,partial))
                        emit(null)
                    }
                    merge(frames,cache.trims.map{null}).conflate().collect{frame->
                        if(frame==null){
                            renderer.close()
                            active=null
                            return@collect
                        }
                        val (v,size,drag)=frame
                        if((v.level<print.lastLevel)!=partial)return@collect
                        val start=if(options.measure!=null)System.nanoTime() else 0L
                        val cold=active==null
                        val gpu=active?:checkNotNull(renderer.open()).also{
                            it.attach(front.surface,back?.surface)
                            active=it
                        }
                        // Drop a stale drag request when the GPU is busy.
                        // A final full-quality frame must always reach the display.
                        var retries=0
                        while(!gpu.present(size.width,size.height,v.angle,v.level,v.zoom,drag,coroutineContext[Job])){
                            if(drag)break
                            check(retries++<120)
                            delay(8)
                        }
                        options.measure?.invoke(v.level,drag,cold,gpu.lastUploadBytes,gpu.residentBytes,System.nanoTime()-start)
                    }
                }
            }
        }catch(e:CancellationException){throw e}
        catch(e:LinkageError){Log.w("PlateDisplay","No native display",e);onFailure()}
        catch(e:Exception){Log.w("PlateDisplay","Using bitmap preview",e);onFailure()}
        finally{
            front.release()
            back?.release()
        }
    }
}
