package com.daxiaamu.bambumonitor

import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.*
import kotlinx.coroutines.*

// Only in -PscreenBench builds. Place housing.3mf in build/display/assets.
// Drive the normal Compose gesture handler without drawing a touch indicator.
class DisplayBench:ComponentActivity(){
    private val thread=HandlerThread("FrameMetrics")
    private val listener=Window.OnFrameMetricsAvailableListener{_,m,drops->
        val start=m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val elapsed=m.getMetric(FrameMetrics.TOTAL_DURATION)
        Log.i("DisplayBench","WINDOW,$start,$elapsed,$drops")
    }

    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        thread.start()
        window.addOnFrameMetricsAvailableListener(listener,Handler(thread.looper))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window,false)
        WindowCompat.getInsetsController(window,window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        val direct=intent.getBooleanExtra("direct",true)
        val partial=intent.getBooleanExtra("partial",false)
        val vk=intent.getBooleanExtra("vulkan",false)
        val blocks=intent.getBooleanExtra("blocks",true)
        val advance=intent.getBooleanExtra("advance",false)
        val settings=PreviewOptions(vk,blocks){level,drag,cold,upload,bytes,ns->
            if(!drag)Log.i("DisplayBench","SUBMIT,$level,$cold,$upload,$bytes,$ns,${System.nanoTime()}")
        }
        setContent{
            var layer by remember{mutableIntStateOf(43)}
            var model by remember{mutableStateOf<ModelPreview?>(null)}
            LaunchedEffect(Unit){
                model=withContext(Dispatchers.IO){
                    val file=File(cacheDir,"housing.3mf")
                    assets.open(file.name).use{source->file.outputStream().use{source.copyTo(it)}}
                    val print=ZipFile(file).use{zip->
                        check(NativePath.available)
                        parsePreview(null){zip.getInputStream(zip.getEntry("Metadata/plate_1.gcode"))}
                    }!!
                    check(print.layerTop.size==87)
                    ModelPreview(print=print)
                }
                Log.i("DisplayBench","READY,$direct,$partial,${window.decorView.width},${window.decorView.height}")
                delay(4000)
                if(advance){
                    for(i in (44..55).toList()+listOf(71,15,43)){
                        Log.i("DisplayBench","LAYER,$i,${System.nanoTime()}")
                        layer=i
                        delay(620)
                    }
                    Log.i("DisplayBench","END,${System.nanoTime()}")
                    return@LaunchedEffect
                }
                val down=SystemClock.uptimeMillis()
                val w=window.decorView.width
                val h=window.decorView.height
                fun touch(action:Int,x:Float){
                    val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,h*.5f,0)
                    event.source=InputDevice.SOURCE_TOUCHSCREEN
                    dispatchTouchEvent(event)
                    event.recycle()
                }
                touch(MotionEvent.ACTION_DOWN,w*.5f)
                val cpu=android.os.Process.getElapsedCpuTime()
                val start=withFrameNanos{it}
                Log.i("DisplayBench","START,$start")
                while(true){
                    val t=withFrameNanos{(it-start)/1e9}
                    touch(MotionEvent.ACTION_MOVE,w*(.5f+.31f*sin(PI*t).toFloat()))
                    if(t>=10.0)break
                }
                touch(MotionEvent.ACTION_UP,w*.5f)
                Log.i("DisplayBench","END,${System.nanoTime()}")
                Log.i("DisplayBench","CPU,${android.os.Process.getElapsedCpuTime()-cpu}")
                delay(7200)
                touch(MotionEvent.ACTION_DOWN,w*.5f)
                touch(MotionEvent.ACTION_MOVE,w*.6f)
                touch(MotionEvent.ACTION_UP,w*.6f)
                delay(1600)
                Log.i("DisplayBench","RESUMED")
            }
            model?.let{
                ModelView(it,true,Modifier.fillMaxSize(),
                    if(partial)Report(layer=layer,layers=87) else null,direct,settings)
            }
        }
    }
    override fun onDestroy(){
        window.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
        super.onDestroy()
    }
}
