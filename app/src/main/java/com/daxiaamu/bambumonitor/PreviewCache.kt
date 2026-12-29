package com.daxiaamu.bambumonitor

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlinx.coroutines.flow.MutableSharedFlow

internal val LocalPreviewActive=compositionLocalOf{true}

// Shared policy only. Each worker owns (and releases) its own graphics objects.
@Suppress("DEPRECATION","OVERRIDE_DEPRECATION")
internal class PreviewCache(private val heapMiB:Int):ComponentCallbacks2 {
    val trims=MutableSharedFlow<Unit>(extraBufferCapacity=1)
    var visible by mutableStateOf(true)
    fun idleMs(full:Boolean,partial:Boolean):Long=when{
        !full && !partial -> 6000L
        heapMiB<192 -> 12000L
        heapMiB<256 -> 30000L
        else -> 90000L
    }
    override fun onTrimMemory(level:Int){trims.tryEmit(Unit)}
    override fun onLowMemory(){trims.tryEmit(Unit)}
    override fun onConfigurationChanged(config:Configuration){}
}

@Composable internal fun rememberPreviewCache(enabled:Boolean):PreviewCache {
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalView.current.findViewTreeLifecycleOwner()?.lifecycle
    val cache=remember(context){PreviewCache(context.getSystemService(ActivityManager::class.java)?.memoryClass?:128)}
    DisposableEffect(cache,lifecycle,enabled){
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_STOP){
                cache.visible=false
                cache.trims.tryEmit(Unit)
            }
            if(event==Lifecycle.Event.ON_START)cache.visible=true
        }
        if(enabled){
            cache.visible=lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED)!=false
            lifecycle?.addObserver(observer)
            context.registerComponentCallbacks(cache)
        }
        onDispose{
            if(enabled){
                lifecycle?.removeObserver(observer)
                context.unregisterComponentCallbacks(cache)
            }
        }
    }
    return cache
}
