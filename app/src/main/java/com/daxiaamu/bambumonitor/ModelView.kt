package com.daxiaamu.bambumonitor

import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class HomeModel(val preview:ModelPreview,val load:ModelLoad=ModelLoad(preview.interactive),val retry:()->Unit){
    private var still by mutableStateOf<Pair<Int,ImageBitmap>?>(null)
    fun save(level:Int,image:ImageBitmap){still=level to image}
    fun frameFor(level:Int?)=still?.takeIf{it.first==level}?.second
}
internal val LocalModel=staticCompositionLocalOf<HomeModel?>{null}

@Composable internal fun rememberHomeModel(app:PanelApp,r:Report,demo:Boolean,online:Boolean,visible:Boolean):HomeModel?{
    if(!online || !r.printing)return null
    if(!demo){
        val cache=app.bambu.previews
        val entry=cache.state.collectAsState().value?.takeIf{it.source.matches(r)}?:return null
        LaunchedEffect(entry.source,entry.evicted,visible){
            if(entry.evicted && visible)cache.retry(entry.source)
        }
        return remember(entry){HomeModel(entry.preview,entry.load){cache.retry(entry.source)}}
    }
    val key=r.modelKey()
    var model by remember(key){mutableStateOf(ModelPreview(note="读取模型…"))}
    var refresh by remember(key){mutableIntStateOf(0)}
    LaunchedEffect(key,visible,refresh){
        if(visible && !model.interactive)model=platePreview(null,Plate(1),when{
            r.name.contains("支架")-> r.plateIndex?:1
            r.name.contains("方块")->3
            else ->0
        })
    }
    return remember(model){HomeModel(model){refresh++}}
}

// A single small-frame producer survives tab changes. The viewer can subscribe in
// the middle of a render instead of creating a second engine for the same layer.
@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun PrepareHomeFrame(home:HomeModel?,r:Report,enabled:Boolean,showing:Boolean,
    startup:PreviewStart?){
    val preview=home?.preview?:return
    val print=preview.print?:return
    val cache=rememberPreviewCache(true)
    val context=androidx.compose.ui.platform.LocalContext.current.applicationContext
    val level by rememberUpdatedState(print.level(r.layer,r.layers,r.progress))
    val onscreen by rememberUpdatedState(showing)
    val active=enabled && cache.visible && preview.interactive
    LaunchedEffect(home,active){
        if(!active)return@LaunchedEffect
        (startup?:PreviewStart()).render(context,print,preview.palette,PreviewOptions.default){renderer->
            renderer.load=home.load
            var last=0L
            val requests=snapshotFlow{level to onscreen}.transformLatest{(z,visible)->
                // A hidden preview draws only on a layer change, at most twice
                // a minute. Opening the viewer bypasses the throttle immediately.
                if(!visible && last!=0L)delay((last+30000L-now()).coerceAtLeast(0))
                emit(z)
                if(visible)delay(cache.idleMs(false,z<print.lastLevel))
                emit(null)
            }
            merge(requests,cache.trims.map{null}).buffer(2).collect{z->
                if(z==null){
                    renderer.close()
                }else if(z==level && home.frameFor(z)==null){
                    val image=renderer.frame(972,720,ViewAngle(),z,1f,972,coroutineContext[Job])
                    ensureActive()
                    last=now()
                    if(image!=null)home.save(z,image.asImageBitmap())
                    else if(onscreen)preview.issue="当前无法显示 3D 预览"
                }
            }
        }
    }
}

private fun decodeThumbnail(data:ByteArray?):ImageBitmap? {
    data?:return null
    val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
    BitmapFactory.decodeByteArray(data,0,data.size,bounds)
    if(bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048)return null
    return BitmapFactory.decodeByteArray(data,0,data.size)?.asImageBitmap()
}

internal data class ViewAngle(val yaw:Float=.55f,val pitch:Float=.40f){
    // Positive yaw projects the near face to the left. Keep it under the finger.
    fun drag(dx:Float,dy:Float,width:Int,height:Int)=ViewAngle(
        yaw-dx*5/width,(pitch+dy*3/height).coerceIn(-1.52f,1.52f))
}
internal data class ViewRequest(val angle:ViewAngle,val level:Int,val zoom:Float,val aspect:Float)
@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun ModelView(model:ModelPreview,full:Boolean,mod:Modifier=Modifier,report:Report?=null,
    directOutput:Boolean=true,options:PreviewOptions=PreviewOptions.default) {
    val print=model.print?.takeIf{model.interactive}
    var fallback by remember(print,full){mutableStateOf(false)}
    val direct=directOutput && full && print!=null && !fallback
    var presented by remember(print,full){mutableStateOf(false)}
    var frame by remember(print,full){mutableStateOf<Pair<ImageBitmap,Float>?>(null)}
    val inset=if(full)28.dp else 0.dp
    val insetPx=with(androidx.compose.ui.platform.LocalDensity.current){inset.roundToPx()}
    var aspect by remember(full){mutableFloatStateOf(if(full)0f else 1.35f)}
    var angle by remember(print){mutableStateOf(ViewAngle())}
    var zoom by remember(print){mutableFloatStateOf(1f)}
    val plate=model.plate
    val still=remember(plate){decodeThumbnail(plate?.thumb)}
    val level by rememberUpdatedState(print?.level(report?.layer,report?.layers,report?.progress))
    val home=LocalModel.current?.takeIf{it.preview===model}
    val exact=home?.frameFor(level)
    // During a live layer transition keep the previous frame on screen until
    // its replacement arrives. Never use a stale frame on entry or after a seek.
    var displayed by remember(home,full){mutableStateOf<Pair<Int,ImageBitmap>?>(null)}
    val currentLevel=level
    if(!full && home!=null && currentLevel!=null && exact!=null){
        SideEffect{displayed=currentLevel to exact}
    }
    val cached=exact?:displayed?.takeIf{it.first<(level?:-1)}?.second
    val context=androidx.compose.ui.platform.LocalContext.current.applicationContext
    val startup=LocalPreviewStart.current
    val cache=rememberPreviewCache(print!=null)
    val visible=cache.visible && LocalPreviewActive.current
    LaunchedEffect(model,print,full,direct,visible){
        if(!visible)return@LaunchedEffect
        if(print==null || direct || (!full && home!=null))return@LaunchedEffect
        if(!full && report==null && frame!=null)return@LaunchedEffect
        val palette=model.palette
        (startup?:PreviewStart()).render(context,print,palette,options){renderer->
            renderer.load=home?.load
            var previous:ViewRequest?=null
            val frames=snapshotFlow{ViewRequest(angle,level?:print.lastLevel,zoom,aspect)}
                .transformLatest{request->
                    if(request.aspect<=0f)return@transformLatest
                    val last=previous
                    previous=request
                    if(full && (request.angle!=ViewAngle() || request.zoom!=1f)){
                        // Compose already scales the last image at touch rate.
                        // Pure pinch gestures need just one sharp render after settling.
                        if(last==null || request!=last.copy(zoom=request.zoom))
                            emit(request to FilamentPreview.DRAG_HEIGHT)
                        delay(180)
                    }
                    emit(request to if(full)FilamentPreview.STILL_HEIGHT else 720)
                    delay(cache.idleMs(full,request.level<print.lastLevel))
                    emit(null)
                }
            merge(frames,cache.trims.map{null}).conflate().collect{frameRequest->
                if(frameRequest==null){
                    renderer.close()
                }else{
                    val (request,h)=frameRequest
                    val w=(h*request.aspect).roundToInt()
                    val image=renderer.frame(w,h,request.angle,request.level,request.zoom,
                        (h*1.35f).roundToInt(),coroutineContext[Job])
                    ensureActive()
                    if(image==null){
                        model.issue="当前无法显示 3D 预览"
                        return@collect
                    }
                    frame=image.asImageBitmap() to request.zoom
                }
            }
        }
    }
    val gesture=if(!full)Modifier else Modifier.pointerInput(print){
        detectTransformGestures { _,pan,factor,_->
            zoom=(zoom*factor).coerceIn(.65f,3.5f)
            if(print!=null)angle=angle.drag(pan.x,pan.y,size.width,size.height)
        }
    }.pointerInput(print){detectTapGestures(onDoubleTap={angle=ViewAngle();zoom=1f})}
    // Measure even when the file has no thumbnail. Otherwise the first bitmap
    // triggers the measurement and a second full-resolution draw.
    Box(mod.onSizeChanged{
        if(full && it.width>0 && it.height>insetPx)
            aspect=(it.width.toFloat()/(it.height-insetPx)).coerceIn(1.35f,2.3f)
    }.clipToBounds().background(Brush.radialGradient(listOf(Color(0xff28404a),Color(0xff101922))))
        .then(gesture),contentAlignment=Alignment.Center){
        val live=direct && presented
        val image=frame?.first?:cached?:still
        val ready=frame!=null || cached!=null || live
        val loading=model.note.endsWith("…") || print!=null
        val load=home?.load
        val pending=load!=null && loading && !ready && model.issue==null
        // The thumbnail and the parsed geometry belong to the same load. Keep
        // the reveal alive across both, but never flash it on a warm frame.
        var show by remember(load){mutableStateOf(false)}
        LaunchedEffect(load,pending){
            if(pending){delay(160);show=true}
            else show=false
        }
        val reveal by key(load){
            animateFloatAsState(if(show && pending)1f else 0f,tween(if(pending)120 else 260),label="模型显现")
        }
        if(ready)Canvas(Modifier.fillMaxSize()){
            val center=Offset(size.width*.5f,size.height*.91f)
            with(drawContext.canvas){
                save();translate(center.x,center.y);scale(1f,.16f)
                drawCircle(Brush.radialGradient(listOf(Color.Black.copy(.52f),Color.Transparent),
                    Offset.Zero,size.height*.43f),size.height*.43f,Offset.Zero)
                restore()
            }
        }
        if(direct){
            DirectPreview(model,print,cache,options,Modifier.fillMaxSize().padding(top=inset),
                { ViewRequest(angle,level?:print.lastLevel,zoom,aspect) },
                onReady={presented=true},onFailure={fallback=true})
        }
        if(!live){
            if(image!=null){
                Image(image,if(frame!=null || cached!=null)"三维打印模型" else "打印盘预览",Modifier.fillMaxSize()
                    .padding(top=inset)
                    .then(if(reveal>0f)Modifier.blur((8f*reveal).dp) else Modifier)
                    .graphicsLayer{
                        alpha=1f-.32f*reveal
                        val factor=zoom/(frame?.second?:1f)
                        scaleX=factor;scaleY=factor
                    },contentScale=ContentScale.Fit)
            }else if(loading){
                if(load==null)CircularProgressIndicator(Modifier.size(32.dp),color=Mint)
            }else Txt(model.status.ifBlank{"暂无模型预览"},15,Muted)
        }
        if(load!=null && reveal>0f && (pending || ready))ModelLoadIndicator(load,ready,reveal)
        if(full && (image!=null || live)){
            Row(Modifier.align(Alignment.BottomStart).padding(12.dp).background(BG.copy(.86f),CircleShape)
                .clickable{angle=ViewAngle();zoom=1f}.padding(horizontal=14.dp,vertical=10.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                Glyph(Icons.Rounded.RestartAlt,Mint,19);Txt("复位",15,White)
            }
            Txt(if(print==null)"双指缩放" else "拖动旋转 · 双指缩放",14,Muted,false,
                Modifier.align(Alignment.TopCenter).padding(top=12.dp).background(BG.copy(.75f),CircleShape)
                    .padding(horizontal=12.dp,vertical=5.dp))
        }
    }
}

@Composable private fun ModelLoadIndicator(load:ModelLoad,ready:Boolean,opacity:Float){
    val progress by load.percent.collectAsState()
    val smooth by animateFloatAsState(progress.toFloat(),tween(140),label="模型加载进度")
    val percent=if(ready)100 else smooth.roundToInt()
    Box(Modifier.size(92.dp).graphicsLayer{alpha=opacity}.background(BG.copy(.86f),CircleShape),
        contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize().padding(4.dp)){
            val width=3.dp.toPx()
            drawCircle(White.copy(.12f),style=Stroke(width))
            drawArc(Mint,-90f,percent*3.6f,false,style=Stroke(width,cap=StrokeCap.Round))
        }
        Column(horizontalAlignment=Alignment.CenterHorizontally){
            Txt("$percent%",22,White,true)
            Txt("模型加载",12,Muted)
        }
    }
}

@Composable internal fun FileModel(file:java.io.File?,plate:Plate,example:Int?,mod:Modifier,
    publish:(ModelPreview)->Unit){
    var model by remember(file,plate,example){mutableStateOf(ModelPreview(plate,note="生成 3D…"))}
    var full by remember(plate){mutableStateOf(false)}
    LaunchedEffect(file,plate,example){
        publish(model)
        model=platePreview(file,plate,example)
        publish(model)
    }
    Box(mod.clip(PanelCardShape).clickable(enabled=model.available){full=true}){
        // Opening the dialog during parsing must not start two Filament engines.
        CompositionLocalProvider(LocalPreviewActive provides (LocalPreviewActive.current && !full)){
            ModelView(model,false,Modifier.fillMaxSize())
        }
        if(model.available || model.note.endsWith("…"))Row(Modifier.align(Alignment.TopEnd).padding(5.dp)
            .background(BG.copy(.84f),CircleShape).padding(horizontal=8.dp,vertical=5.dp),
            verticalAlignment=Alignment.CenterVertically){
            Txt(if(model.interactive)"3D" else model.status,15,Mint,true)
            if(model.available)Glyph(Icons.Rounded.Fullscreen,White,22,"放大模型")
        }
    }
    if(full) Dialog(onDismissRequest={full=false},properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        Box(Modifier.fillMaxSize().background(BG).safeDrawingPadding()){
            ModelView(model,true,Modifier.fillMaxSize())
            FullscreenBack("返回文件预览"){full=false}
        }
    }
}
