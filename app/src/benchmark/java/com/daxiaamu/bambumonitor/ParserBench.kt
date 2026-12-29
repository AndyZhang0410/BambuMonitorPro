package com.daxiaamu.bambumonitor

import android.os.Debug
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException

// Runs as an isolated shell process, without launching the panel or a printer session.
// Both engines share this minified APK, ART configuration and input source.
internal object ParserBench {
    private var sink:PrintModel?=null

    private fun load(f:File,native:Boolean):PrintModel {
        val parsed=if(f.name.endsWith(".3mf")) ZipFile(f).use{zip->
            val entry=zip.getEntry("Metadata/plate_1.gcode")!!
            parsePreview(null,native){zip.getInputStream(entry)}
        } else parsePreview(null,native){f.inputStream()}
        return checkNotNull(parsed)
    }

    private fun packed(m:PrintModel)=Extrusions::class.java.getDeclaredField("data").run{
        isAccessible=true
        get(m.paths) as ShortArray
    }

    private fun checkPair(name:String,k:PrintModel?,r:PrintModel?,verbose:Boolean=false) {
        if(k==null || r==null){check(k===r){"$name missing model"};return}
        check(k.layerTop.contentEquals(r.layerTop) && k.lastLevel==r.lastLevel){"$name layer mismatch"}
        val a=packed(k)
        val b=packed(r)
        check(a.size==b.size){"$name count "+a.size+" vs "+b.size}
        if(!a.contentEquals(b)) {
            val diff=a.indices.filter{a[it]!=b[it]}
            error("$name "+diff.size+" packed differences "+diff.take(10).map{"$it="+a[it]+"/"+b[it]})
        }
        if(!verbose)return
        val u=k.paths.geometry()
        val v=r.paths.geometry()
        check(u.sx==v.sx && u.sy==v.sy && u.sz==v.sz)
        val colors=IntArray(64){it*17171}
        val hash=MessageDigest.getInstance("SHA-256")
        for(i in 0 until u.count step PrintGeometry.BATCH){
            val n=minOf(u.count-i,PrintGeometry.BATCH)
            val vertices=u.vertices(i,n,colors)
            check(vertices==v.vertices(i,n,colors)){"$name vertices at $i"}
            hash.update(vertices)
        }
        println("MATCH,$name,segments="+u.count+",layers="+k.layerTop.size+",vertices_sha256="+hash.digest().joinToString(""){"%02x".format(it)})
    }

    private fun cases(){
        val pre="M83\nG0 X20 Y20 Z0.2\n"
        val square="G1 X50 E1\nG1 Y50 E1\nG1 X20 E1\nG1 Y20 E1"
        val fixtures=listOf("", "G28\nG1 X20 Y20",pre+square,
            pre+"G1 X80 E1\n;layer:0\n;feature:brim\nG1 Y25 E2\n;feature:wall\n"+square,
            pre+";height:0.1\n;width:0.6\nT2\nG2 X20 Y20 I5 J0 E1\nG3 X30 Y20 I5 E1",
            pre+"G91\nG1X10E1\nG1Y10E1\n;flush_start\nG1X1E1\n;flush_end\nG1X2E1",
            "M82\r\nG0 X1 Y1\r\nG92 E0\nG1 X20 E1\nG1 X90 E-1\nG1 X82 E4",
            pre+"G1 X50 E1\n;WIPE_START\nG1 X20 E1\n;WIPE_END\nT255\nG1 X5 E1",
            pre+"G1 X50 E1"+" ".repeat(2100)+"\n"+square,
            ";".repeat(65532)+"\n"+pre+square,
            pre+";LAYER_CHANGE\nG1 X30 E1\n;CHANGE_LAYER\nG1 Z0.4 Y30 E1\n",
            pre+"G1 X299 E1\nG1 X12 E1\nG1 X10 E1\nG1 X--3 Y+8 E.33")
        for((i,s) in fixtures.withIndex()){
            fun parse(native:Boolean)=parsePreview(null,native){s.byteInputStream()}
            checkPair("fixture$i",parse(false),parse(true))
        }
        val job=Job()
        val stream=object:InputStream(){
            override fun read()=-1
            override fun read(b:ByteArray):Int {job.cancel();b[0]=10;return 1}
        }
        check(runCatching{NativePath(stream,job).build()}.exceptionOrNull() is CancellationException)
        println("CASES,"+fixtures.size+",cancellation=ok")
    }

    private fun mem(key:String)=File("/proc/self/status").useLines{lines->
        lines.first{it.startsWith(key+":")}.substringAfter(':').trim().substringBefore(' ').toLong()
    }

    @JvmStatic fun main(args:Array<String>){
        val dir=File(args[0])
        check(NativePath.available){"Cannot load libbambu_path.so"}
        if(args[1]=="check"){
            cases()
            for(file in args.drop(2)) {
                val f=File(dir,file)
                checkPair(f.name,load(f,false),load(f,true),true)
            }
            return
        }
        val file=File(dir,args[2])
        if(args[1]=="memory"){
            val native=args[3]=="rust"
            System.gc()
            Thread.sleep(100)
            val base=mem("VmRSS")
            val before=mem("VmHWM")
            sink=load(file,native)
            val peak=mem("VmHWM")
            println("MEM,"+file.name+","+args[3]+",$base,$before,$peak,"+mem("VmRSS"))
            return
        }
        check(args[1]=="time")
        val repeats=args[3].toInt()
        for(i in -10 until repeats){
            for(native in if(i%2==0)listOf(false,true) else listOf(true,false)){
                sink=null
                val cpu=Debug.threadCpuTimeNanos()
                val start=System.nanoTime()
                val model=load(file,native)
                val ns=System.nanoTime()-start
                val threadNs=Debug.threadCpuTimeNanos()-cpu
                sink=model
                if(i>=0)println("TIME,"+file.name+",$i,"+(if(native)"rust" else "kotlin")+",$ns,$threadNs,"+model.lastLevel)
            }
        }
    }
}
