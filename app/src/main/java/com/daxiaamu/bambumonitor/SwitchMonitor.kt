package com.daxiaamu.bambumonitor

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

// Main-thread owner of read-only requests. A command supersedes a pending read
// even when the command's acknowledgement arrives before that read.
internal class SwitchMonitor(
    private val scope:CoroutineScope,
    private val readings:MutableStateFlow<Map<String,Reading>>,
    private val clock:()->Long=::now,
    private val fetch:suspend (Config,List<Device>)->Map<String,Result<Boolean>> = { cfg,group ->
        withContext(Dispatchers.IO){
            val first=group.first()
            if(first.route==Route.MI)Xiaomi(cfg.mi).switches(group)
            else mapOf(first.key to Result.success(operate(cfg,first)))
        }
    }
){
    private class Check(val start:Long,val failures:Int=0,val waiting:Boolean=false,val verify:Boolean=false)
    private val checks=mutableMapOf<String,Check>()

    fun retain(keys:Set<String>){checks.keys.retainAll(keys)}
    fun beginWrite(key:String){checks.remove(key)}
    fun afterWrite(key:String,uncertain:Boolean){checks[key]=Check(clock(),verify=uncertain)}

    fun poll(cfg:Config,awake:Boolean,manual:Device?=null){
        val at=clock()
        val due=(manual?.let{listOf(it)}?:cfg.devices).filter{d->
            if(d.isMeter || readings.value[d.key]?.busy==true)return@filter false
            val prev=checks[d.key]?:return@filter true
            if(prev.waiting)return@filter false
            val interval=when{
                prev.verify -> 2500L
                !awake -> 60_000L
                prev.failures>0 -> minOf(60_000L,5000L shl (prev.failures-1).coerceAtMost(4))
                d.route==Route.MI -> 5000L
                else -> 3000L
            }
            manual!=null || at-prev.start>=interval
        }
        if(due.isEmpty())return
        val (cloud,local)=due.partition{it.route==Route.MI}
        for(group in cloud.chunked(8))read(cfg,group,at)
        for(device in local)read(cfg,listOf(device),at)
    }

    private fun read(cfg:Config,group:List<Device>,at:Long){
        val pending=group.associate{d->
            val check=Check(at,checks[d.key]?.failures?:0,waiting=true)
            checks[d.key]=check
            d.key to check
        }
        // Normal refreshes keep a known switch interactive and don't redraw it.
        val initial=pending.keys.filter{readings.value[it]==null}
        if(initial.isNotEmpty())readings.value=readings.value+initial.associateWith{Reading(busy=true,note="")}
        scope.launch {
            val results=try{fetch(cfg,group)}
                catch(e:CancellationException){throw e}
                catch(e:Exception){pending.keys.associateWith{Result.failure<Boolean>(e)}}
            val next=readings.value.toMutableMap()
            for((key,check) in pending){
                if(checks[key]!==check)continue
                val old=next[key]?:Reading()
                val result=results[key]?:Result.failure(DeviceError("缺少开关状态"))
                val failures=if(result.isSuccess)0 else check.failures+1
                result.onSuccess{next[key]=Reading(it,note="")}.onFailure{
                    // Allow one transient read failure. Never unlock a failed write
                    // until we have actually obtained the state.
                    if(!old.canToggle || failures>1 || it.explain()==AUTH_EXPIRED)next[key]=old.failed(it.explain())
                }
                checks[key]=Check(if(failures==0)at else clock(),failures)
            }
            readings.value=next
        }
    }
}
