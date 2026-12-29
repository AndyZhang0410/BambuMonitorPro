package com.daxiaamu.bambumonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import com.google.android.filament.*
import com.google.android.filament.Material as FilamentMaterial
import com.google.android.filament.VertexBuffer.VertexAttribute.*
import com.google.android.filament.VertexBuffer.AttributeType.*
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

// Owned by one worker thread. Render on demand only, including on the home
// screen: a stationary plate should not keep submitting frames to the GPU.
internal class FilamentPreview private constructor(private val engine:Engine,private val vertexBudget:Int):Closeable {
    companion object {
        fun futureFilter()=ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                .14f,.48f,.08f,0f,36f, .14f,.48f,.08f,0f,50f,
                .14f,.48f,.08f,0f,60f, 0f,0f,0f,.53f,0f)))
        const val DRAG_HEIGHT=400
        const val STILL_HEIGHT=1080
        fun open(vertexBudget:Int,vulkan:Boolean=false):FilamentPreview {
            Filament.init()
            val engine=Engine.create(if(vulkan)Engine.Backend.VULKAN else Engine.Backend.OPENGL)
            return try{
                if(vulkan)check(engine.backend==Engine.Backend.VULKAN)
                FilamentPreview(engine,vertexBudget)
            }catch(t:Throwable){engine.destroy();throw t}
        }
    }
    private val entities=EntityManager.get()
    private val scene=engine.createScene()
    private val renderer=engine.createRenderer()
    private val view=engine.createView()
    private val cameraId=entities.create()
    private val camera=engine.createCamera(cameraId)
    private val sun=entities.create()
    private val manager=engine.renderableManager
    private var environment:IndirectLight?=null
    private var material:FilamentMaterial?=null
    private var indices:IndexBuffer?=null
    private var swap:SwapChain?=null
    private var futureSwap:SwapChain?=null
    private var futureRenderer:Renderer?=null
    private var interactive=false
    private var width=0
    private var height=0
    private var pixels:ByteBuffer?=null
    private lateinit var mesh:PrintGeometry
    private lateinit var plan:PrintGeometry.Plan
    private var layerTops=IntArray(0)
    private var scratch:ByteBuffer?=null
    private var configuredDrag:Boolean?=null
    private var splitBatch:Batch?=null
    var load:ModelLoad?=null
    var lastUploadBytes=0
        private set
    val residentBytes get()=plan.bytes+motionBytes
    private var motionBytes=0
    private class Motion(val buffer:IndexBuffer,val split:Int,val total:Int)
    private class Batch(val id:Int,val vertices:VertexBuffer,val block:PrintGeometry.Block,val first:Int,val count:Int){
        var motion:Motion?=null
    }
    private val batches=ArrayList<Batch>()

    fun configure(paths:Extrusions,palette:IntArray,shader:ByteArray,tops:IntArray=IntArray(0)){
        setModel(paths,palette,tops)
        initialize(shader)
    }

    fun setModel(paths:Extrusions,palette:IntArray,tops:IntArray){
        layerTops=tops
        source=paths
        colors=palette
    }

    fun initialize(shader:ByteArray){
        val bytes=ByteBuffer.allocateDirect(shader.size).apply{put(shader);flip()}
        val polymer=FilamentMaterial.Builder().payload(bytes,shader.size).build(engine)
        material=polymer
        LightManager.Builder(LightManager.Type.DIRECTIONAL).color(1f,.98f,.95f)
            .direction(.42f,.19f,-.9f).intensity(79_000f).castShadows(true)
            .shadowOptions(LightManager.ShadowOptions().apply{
                mapSize=1024;constantBias=.0006f;normalBias=.8f
            }).build(engine,sun)
        scene.addEntity(sun)
        val ambient=IndirectLight.Builder().irradiance(1,floatArrayOf(.83f,.93f,1f))
            .intensity(12_000f).build(engine)
        environment=ambient
        scene.indirectLight=ambient
        camera.setExposure(16f,1f/125f,100f)
        view.scene=scene
        view.camera=camera
        view.blendMode=View.BlendMode.TRANSLUCENT
        view.setShadowType(View.ShadowType.PCF)
        view.antiAliasing=View.AntiAliasing.FXAA
        renderer.clearOptions=Renderer.ClearOptions().apply{
            clear=true;clearColor=floatArrayOf(0f,0f,0f,0f)
        }
    }

    private lateinit var source:Extrusions
    private lateinit var colors:IntArray
    private var uploadedLevel:Int?=null

    // Compile the same lit, shadow and post-processing variants while FTPS is busy.
    // This private target never reaches the screen. No readback or CPU fence.
    fun prime(){
        val sample=Extrusions.allocate(1)?:return
        val level=sample.relativeZ(sample.add(0.0,0.0,1.0,0.0,.2,.42,.2,0))
        setModel(sample,intArrayOf(0xffffff),IntArray(0))
        uploadLevel(level,false,null)
        resize(64,64)
        project(64,64,.55f,.4f,1f,64)
        select(true)
        // Keep commands on the real renderer. Destroying a throwaway renderer
        // here would force shader compilation to finish before uploading the mesh.
        if(renderer.beginFrame(swap!!,System.nanoTime())){
            try{renderer.render(view)}finally{renderer.endFrame()}
        }
        engine.flush()
        releaseBuffers()
        engine.destroySwapChain(swap!!)
        swap=null
        pixels=null
        width=0
        height=0
        uploadedLevel=null
        configuredDrag=null
    }

    private fun release(batch:Batch){
        scene.removeEntity(batch.id)
        engine.destroyEntity(batch.id)
        entities.destroy(batch.id)
        engine.destroyVertexBuffer(batch.vertices)
        batch.motion?.let{
            motionBytes-=it.total*2
            engine.destroyIndexBuffer(it.buffer)
        }
    }

    private fun releaseBuffers(){
        batches.forEach(::release)
        indices?.let{engine.destroyIndexBuffer(it)}
        batches.clear()
        indices=null
    }

    private fun uploadLevel(level:Int,forDisplay:Boolean,job:Job?){
        lastUploadBytes=0
        if(level==uploadedLevel)return
        if(indices==null){
            mesh=source.geometry()
            plan=mesh.Plan(layerTops,level,vertexBudget)
            val n=min(mesh.count,PrintGeometry.BATCH)
            val ib=IndexBuffer.Builder().indexCount(n*36)
                .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine)
            indices=ib
            ib.setBuffer(engine,PrintGeometry.indices(n))
        }
        plan.move(level)
        job?.ensureActive()
        configuredDrag=null
        splitBatch=null
        // A memory-budget fallback replaces the old block objects.
        val reset=plan.blocks.size==1 && batches.firstOrNull()?.block !== plan.blocks.first()
        batches.removeAll{batch->
            val drop=reset || batch.block.dirty
            if(drop)release(batch)
            drop
        }
        val limit=if(forDisplay && NativePath.available && mesh.count>16000)
            minOf(vertexBudget-plan.bytes,12*1024*1024) else 0
        // Reclaim optional drag indices before exceeding the budget on a new cut.
        for(batch in batches){
            if(motionBytes<=limit)break
            batch.motion?.let{
                batch.motion=null
                bind(batch,true)
                engine.destroyIndexBuffer(it.buffer)
                motionBytes-=it.total*2
            }
        }
        if(limit>0 && scratch==null)scratch=ByteBuffer.allocateDirect(PrintGeometry.BATCH*72)
        for(block in plan.blocks)if(block.dirty){
            uploadBlock(block,limit,job)
            lastUploadBytes+=block.bytes
        }
        uploadedLevel=level
        load=null
    }

    private fun uploadBlock(block:PrintGeometry.Block,motionLimit:Int,job:Job?){
        val ib=checkNotNull(indices)
        for(i in block.start until block.start+block.count step PrintGeometry.BATCH){
            job?.ensureActive()
            val count=min(block.start+block.count-i,PrintGeometry.BATCH)
            val data=mesh.vertices(i,count,colors)
            val vb=VertexBuffer.Builder().vertexCount(count*8).bufferCount(1)
                .attribute(POSITION,0,SHORT4,0,16).normalized(POSITION)
                .attribute(TANGENTS,0,BYTE4,8,16).normalized(TANGENTS)
                .attribute(COLOR,0,UBYTE4,12,16).normalized(COLOR).build(engine)
            val id=entities.create()
            val batch=Batch(id,vb,block,i,count)
            batches.add(batch)
            // A second index list reuses the full vertices only while dragging.
            // Build it before Filament takes ownership of the upload buffer.
            val remaining=motionLimit-motionBytes
            val staging=scratch
            if(staging!=null && remaining>0){
                val ranges=NativeMesh.motion(data,staging,count,(block.done-i+block.start).coerceIn(0,count),mesh.dragTolerance)
                val size=ranges.toInt()
                if(size in 1..count*30 && size*2<=remaining){
                    val upload=ByteBuffer.allocateDirect(size*2)
                    staging.clear()
                    staging.limit(size*2)
                    upload.put(staging).flip()
                    val motion=IndexBuffer.Builder().indexCount(size)
                        .bufferType(IndexBuffer.Builder.IndexType.USHORT).build(engine)
                    batch.motion=Motion(motion,(ranges ushr 32).toInt(),size)
                    motion.setBuffer(engine,upload)
                    motionBytes+=size*2
                }
            }
            vb.setBufferAt(engine,0,data)
            RenderableManager.Builder(1).boundingBox(Box(0f,0f,0f,1f,1f,1f))
                .geometry(0,RenderableManager.PrimitiveType.TRIANGLES,vb,ib,0,count*36)
                .material(0,material!!.defaultInstance).castShadows(true).receiveShadows(true)
                .build(engine,id)
            scene.addEntity(id)
            load?.uploaded(lastUploadBytes+(i-block.start+count)*8*PrintGeometry.STRIDE,plan.bytes)
        }
    }

    private fun resize(w:Int,h:Int){
        if(w==width && h==height)return
        swap?.let{engine.destroySwapChain(it)}
        swap=null
        swap=engine.createSwapChain(w,h,SwapChainFlags.CONFIG_READABLE or SwapChainFlags.CONFIG_TRANSPARENT)
        quality(w,h,h==DRAG_HEIGHT)
        pixels=ByteBuffer.allocateDirect(w*h*4)
    }

    private fun quality(w:Int,h:Int,drag:Boolean){
        if(w==width && h==height && interactive==drag)return
        interactive=drag
        view.viewport=Viewport(0,0,w,h)
        view.dynamicResolutionOptions=View.DynamicResolutionOptions().apply{
            enabled=drag
            minScale=if(drag).65f else 1f
            maxScale=1f
            homogeneousScaling=true
            quality=View.QualityLevel.LOW
        }
        view.setShadowingEnabled(!drag)
        view.ambientOcclusionOptions=View.AmbientOcclusionOptions().apply{
            enabled=!drag;radius=.085f;bias=.0015f;intensity=1.15f;power=1.15f;resolution=1f
        }
        view.multiSampleAntiAliasingOptions=View.MultiSampleAntiAliasingOptions().apply{
            enabled=!drag;sampleCount=2
        }
        width=w;height=h
    }

    private fun bind(batch:Batch,printed:Boolean){
        val fast=if(interactive)batch.motion else null
        val total=fast?.total ?: batch.count*36
        val done=batch.block.start+batch.block.done-batch.first
        val cut=when{
            done<=0 -> 0
            done>=batch.count -> total
            else -> fast?.split ?: (done*36)
        }
        val instance=manager.getInstance(batch.id)
        val mask=when(cut){
            0 -> 2
            total -> 1
            else -> {
                splitBatch=batch
                if(printed)1 else 2
            }
        }
        manager.setLayerMask(instance,3,mask)
        val from=if(mask==1)0 else cut
        val length=if(mask==1)cut else total-cut
        manager.setGeometryAt(instance,0,RenderableManager.PrimitiveType.TRIANGLES,
            batch.vertices,fast?.buffer ?: indices!!,from,length)
    }

    private fun select(printed:Boolean){
        // Only one batch can straddle the cut. Switch the two visibility masks
        // without rewriting every entity for each pass and every camera move.
        if(configuredDrag!=interactive){
            splitBatch=null
            for(batch in batches)bind(batch,printed)
            configuredDrag=interactive
        }else splitBatch?.let{bind(it,printed)}
        view.setVisibleLayers(3,if(printed)1 else 2)
    }

    private fun draw(printed:Boolean):Bitmap {
        select(printed)
        val target=pixels!!
        target.clear()
        check(renderer.beginFrame(swap!!,System.nanoTime()))
        try {
            renderer.render(view)
            renderer.readPixels(0,0,width,height,
                Texture.PixelBufferDescriptor(target,Texture.Format.RGBA,Texture.Type.UBYTE))
        }finally{renderer.endFrame()}
        engine.flushAndWait()
        target.rewind()
        return Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).apply{copyPixelsFromBuffer(target)}
    }

    private fun project(w:Int,h:Int,yaw:Float,pitch:Float,zoom:Float,fitWidth:Int){
        val a=cos(yaw.toDouble());val b=sin(yaw.toDouble())
        val c=cos(pitch.toDouble());val d=sin(pitch.toDouble())
        val u=mesh.unitsPerPixel(fitWidth,h,yaw,pitch,zoom)*.5
        camera.setProjection(Camera.Projection.ORTHO,-w*u,w*u,-h*u,h*u,.1,8.0)
        camera.lookAt(4*b*c,-4*a*c,4*d,0.0,0.0,0.0,-b*d,a*d,c)
    }

    // One swap chain per depth pass. Android composites the translucent future
    // layer behind the printed geometry without copying either image to the CPU.
    fun attach(surface:android.view.Surface,future:android.view.Surface?){
        check(swap==null)
        swap=engine.createSwapChain(surface,SwapChainFlags.CONFIG_TRANSPARENT)
        if(future!=null){
            futureSwap=engine.createSwapChain(future,SwapChainFlags.CONFIG_TRANSPARENT)
            futureRenderer=engine.createRenderer().also{it.clearOptions=renderer.clearOptions}
        }
    }

    fun present(w:Int,h:Int,angle:ViewAngle,level:Int,zoom:Float,drag:Boolean,job:Job?):Boolean {
        uploadLevel(level,true,job)
        quality(w,h,drag)
        project(w,h,angle.yaw,angle.pitch,zoom,(h*1.35f).roundToInt())
        val time=System.nanoTime()
        val back=futureRenderer
        if((back!=null && !back.shouldRenderFrame()) || !renderer.shouldRenderFrame())return false
        if(back!=null){
            select(false)
            if(!back.beginFrame(futureSwap!!,time))return false
            try{back.render(view)}finally{back.endFrame()}
        }
        select(true)
        if(!renderer.beginFrame(swap!!,time))return false
        try{renderer.render(view)}finally{renderer.endFrame()}
        return true
    }

    fun render(w:Int,h:Int,yaw:Float,pitch:Float,level:Int,zoom:Float,fitWidth:Int,job:Job?=null):Bitmap {
        uploadLevel(level,h==DRAG_HEIGHT || h==STILL_HEIGHT,job)
        resize(w,h)
        project(w,h,yaw,pitch,zoom,fitWidth)
        val done=plan.printedCount
        if(plan.complete)return draw(true)
        // A transparent upper layer must never obscure an already printed
        // wall. Draw the two disjoint ranges with independent depth buffers.
        val result=if(done>0)draw(true) else Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        val future=draw(false)
        val paint=Paint().apply{
            xfermode=PorterDuffXfermode(PorterDuff.Mode.DST_OVER)
            colorFilter=futureFilter()
        }
        Canvas(result).drawBitmap(future,0f,0f,paint)
        future.recycle()
        return result
    }

    override fun close(){
        engine.destroyView(view)
        futureRenderer?.let{engine.destroyRenderer(it)}
        futureSwap?.let{engine.destroySwapChain(it)}
        engine.destroyRenderer(renderer)
        swap?.let{engine.destroySwapChain(it)}
        releaseBuffers()
        engine.destroyScene(scene)
        material?.let{engine.destroyMaterial(it)}
        environment?.let{engine.destroyIndirectLight(it)}
        engine.destroyEntity(sun);entities.destroy(sun)
        engine.destroyCameraComponent(cameraId);entities.destroy(cameraId)
        engine.destroy()
    }
}
