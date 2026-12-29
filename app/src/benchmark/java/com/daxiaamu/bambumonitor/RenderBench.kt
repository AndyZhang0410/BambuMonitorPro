package com.daxiaamu.bambumonitor

import android.graphics.Bitmap
import android.os.Debug
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import androidx.compose.ui.graphics.asImageBitmap

// Runs in a standalone app_process, with no Activity or printer session.
internal object RenderBench {
    // Start a new shell process for each sample. The model is local, never fetched from a printer.
    private fun first(dir:File,home:Boolean,lead:Long)=runBlocking {
        val file=File(dir,"housing.3mf")
        val start=System.nanoTime()
        val source=async(Dispatchers.Default){
            if(lead>0)delay(lead)
            val ready=System.nanoTime()
            val plate=Slices.read(file).single()
            val metadata=System.nanoTime()
            val model=checkNotNull(readModel(file,plate))
            Triple(ModelPreview(plate,model),metadata-ready,System.nanoTime()-metadata)
        }
        val shader=File(dir,"spool.filamat").readBytes()
        FilamentPreview.open(96*1024*1024).use{gpu->
            gpu.initialize(shader)
            if(lead>=0)gpu.prime()
            val (preview,metadata,parsed)=source.await()
            val model=checkNotNull(preview.print)
            val level=if(home)model.level(43,87,null) else model.lastLevel
            gpu.setModel(model.paths,preview.palette,model.layerTop)
            val attached=System.nanoTime()
            val image=gpu.render(972,720,.55f,.40f,level,1f,972)
            val done=System.nanoTime()
            println("COLD,$home,$metadata,$parsed,${attached-start-metadata-parsed},${done-attached},${done-start},${gpu.lastUploadBytes}")
            val pixels=IntArray(972*720)
            image.getPixels(pixels,0,972,0,0,972,720)
            check(pixels.count{it ushr 24>220}>500)
            println("IMAGE,${pixels.contentHashCode()}")
            if(File(dir,"save").exists())File(dir,"plate.png").outputStream().use{
                image.compress(Bitmap.CompressFormat.PNG,100,it)
            }
            image.recycle()
        }
    }

    // Replay printer states against a local file. No Android Activity or MQTT session.
    private fun preload(dir:File)=runBlocking {
        var downloads=0
        val used=CompletableDeferred<Unit>()
        val cache=PrintCache(this,File(dir,"cache"),{_,out,_->
            downloads++
            File(dir,"housing.3mf").copyTo(out,overwrite=true)
            Slices.read(out).single()
        },{_,file,plate->measureUsage(file,plate);used.complete(Unit)})
        val preparing=Report("PREPARE","housing",gcodeFile="housing.3mf",connectionId=1)
        val running=preparing.copy(state="RUNNING",layer=43,layers=87)
        try{
            val t=System.nanoTime()
            cache.observe(preparing,1,1,true)
            val entry=withTimeout(10000){cache.state.first{it?.preview?.interactive==true}}!!
            val preview=entry.preview
            val model=checkNotNull(preview.print)
            val parsed=System.nanoTime()
            val home=HomeModel(preview){}
            val z=model.level(43,87,null)
            cache.observe(running,1,100,true)
            FilamentPreview.open(96*1024*1024).use{gpu->
                gpu.configure(model.paths,preview.palette,File(dir,"spool.filamat").readBytes(),model.layerTop)
                val image=gpu.render(972,720,.55f,.40f,z,1f,972)
                home.save(z,image.asImageBitmap())
            }
            val ready=System.nanoTime()
            withTimeout(10000){used.await()}
            repeat(20){i->
                cache.observe(running.copy(state=if(i%2==0)"PAUSE" else "RUNNING"),1,1000L+i,false)
            }
            check(cache.state.value?.preview===preview && downloads==1)
            check(home.frameFor(z)!=null && home.frameFor(model.level(44,87,null))==null)
            withTimeout(5000){do {cache.trim();delay(5)}while(cache.state.value?.evicted!=true)}
            cache.retry(entry.source)
            val restored=withTimeout(10000){cache.state.first{it?.preview?.interactive==true}}!!
            check(restored.preview.print!==model && downloads==1)
            cache.observe(running.copy(state="FINISH"),1,5000,false)
            check(cache.state.value==null)
            withTimeout(5000){while(File(dir,"cache").listFiles()!!.isNotEmpty())delay(10)}
            println("PRELOAD,downloads=$downloads,parsed_ns=${parsed-t},frame_ready_ns=${ready-t},pause_reuse=ok,stale_rejected=ok,local_restore=ok,cleanup=ok")
        }finally{cache.clear()}
    }

    @JvmStatic fun main(args:Array<String>){
        val dir=File(args[0])
        val run=args[1]
        if(run=="preload")return preload(dir)
        if(run=="first")return first(dir,args[2].toBoolean(),args.getOrNull(3)?.toLong()?:0L)
        val rounds=args.getOrNull(2)?.toInt()?:12
        check(NativePath.available)
        val model=ZipFile(File(dir,"housing.3mf")).use{zip->
            parsePreview(null,true){zip.getInputStream(zip.getEntry("Metadata/plate_1.gcode"))}
        }!!
        val colors=IntArray(64){if(it==0)0x53d9c2 else 0xe98935}
        val shader=File(dir,"spool.filamat").readBytes()
        val half=model.level(43,87,null)
        val all=model.lastLevel
        println("INPUT,${model.layerTop.size},$half,$all")
        repeat(3){pass->
            val begin=System.nanoTime()
            val mesh=model.paths.geometry().apply{compact(half)}
            val built=System.nanoTime()
            var bytes=0L
            for(i in 0 until mesh.count step PrintGeometry.BATCH)
                bytes+=mesh.vertices(i,minOf(mesh.count-i,PrintGeometry.BATCH),colors).remaining()
            println("MESH,$pass,${mesh.count},$bytes,${built-begin},${System.nanoTime()-built}")
        }
        FilamentPreview.open(96*1024*1024).use{gpu->
            gpu.configure(model.paths,colors,shader)
            fun draw(tag:String,i:Int,h:Int,level:Int,yaw:Float=.55f,zoom:Float=1f,save:Boolean=false) {
                val w=when(h){720->972;400->840;else->2268}
                val cpu=Debug.threadCpuTimeNanos()
                val t=System.nanoTime()
                val image=gpu.render(w,h,yaw,.40f,level,zoom,(1.35f*h).toInt())
                val ns=System.nanoTime()-t
                val cost=Debug.threadCpuTimeNanos()-cpu
                println("FRAME,$tag,$i,$ns,$cost")
                if(save){
                    val pixels=IntArray(w*h)
                    image.getPixels(pixels,0,w,0,0,w,h)
                    val solid=pixels.count{it ushr 24>220}
                    val translucent=pixels.count{it ushr 24 in 125..145}
                    println("SHOT,$tag,$solid,$translucent")
                    check(solid>500)
                    if(level<all)check(translucent>300)
                    File(dir,"$run-$tag.png").outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)}
                }
                image.recycle()
            }
            draw("first",0,720,half,save=true)
            for(i in -2 until rounds)draw("progress",i,720,model.level(44+i,87,null))
            draw("partial",0,1080,half,save=true)
            for(i in -3 until rounds)draw("rotate",i,400,half,.55f+i*.09f,save=i==3)
            draw("still",0,1080,half,.82f,save=true)
            draw("file",0,1080,all,save=true)
            for(i in -3 until rounds)draw("zoom",i,400,all,.82f+i*.04f,1.1f+i*.03f,save=i==3)
            draw("zoomed",0,1080,all,.94f,1.19f,save=true)
            draw("return",0,720,half,save=true)
        }
        val mesh=model.paths.geometry().apply{compact(half)}
        val scratch=ByteBuffer.allocateDirect(PrintGeometry.BATCH*72).order(ByteOrder.nativeOrder())
        var triangles=0
        for(i in 0 until mesh.count step PrintGeometry.BATCH){
            val n=minOf(mesh.count-i,PrintGeometry.BATCH)
            val cut=(mesh.printed(half)-i).coerceIn(0,n)
            val packed=mesh.vertices(i,n,colors)
            check(packed==mesh.vertices(i,n,colors,false)){"Vertex mismatch at $i"}
            val ranges=NativeMesh.motion(packed,scratch,n,cut,mesh.dragTolerance)
            val split=(ranges ushr 32).toInt()
            val total=ranges.toInt()
            check(total in 3..n*36 && total%3==0 && split in 0..total && split%3==0)
            triangles+=if(total<=n*30)total/3 else n*12
            for(j in 0 until total){
                val vertex=scratch.getShort(j*2).toInt() and 65535
                check(vertex<n*8 && (vertex<cut*8)==(j<split)){"Layer boundary crossed"}
            }
        }
        println("EXACT,${mesh.count*8},${mesh.count*12},$triangles")
        println("DONE")
    }
}
