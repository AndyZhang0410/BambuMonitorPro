package com.daxiaamu.bambumonitor

import org.json.JSONObject

// BambuStudio DevFilaSystem: N3F identifies an AMS 2 Pro. dry_time alone
// is also reported by units that cannot be controlled remotely.
data class AmsDryer(
    val stage:Int, val substage:Int, val minutes:Int?, val target:Int?, val hours:Int?,
    val material:String, val reasons:List<Int>?, val remote:Boolean
){
    val running get()=stage==1 || stage==2 || (stage==0 && (minutes?:0)>0)
    val idle get()=stage==0 && !running
    val status get()=when(stage){
        0 -> if(running)"烘干中" else "待机"
        1 -> "检查中"
        2 -> when(substage){1->"升温中";2->"除湿中";else->"烘干中"}
        3 -> "冷却中"
        4 -> "停止中"
        5 -> "烘干故障"
        6 -> "加热失控"
        7 -> "设备测试中"
        else -> "未知状态"
    }
    val remaining get()=minutes?.takeIf{running && it>0}?.let{
        when{
            it<60 -> "${it}m"
            it%60==0 -> "${it/60}h"
            else -> "${it/60}h ${it%60}m"
        }
    }
    val label get()=if(idle)"烘干" else status+(remaining?.let{" $it"}?:"")
    val restriction get()=reasons?.firstOrNull()?.let{
        when(it){
            0 -> "打印任务占用本仓"
            1 -> "AMS 供电不足"
            2 -> "AMS 忙，请稍候"
            3 -> "出料口有耗材，请先退料"
            4 -> "正在启动烘干"
            5 -> "当前模式不支持烘干"
            6 -> "正在烘干"
            7 -> "设备升级中"
            8 -> "请连接 AMS 外接电源"
            9 -> "正在关闭烘干"
            10 -> "请按机身提示手动退料"
            else -> "设备限制烘干，请查看机身提示"
        }
    }
}

internal fun JSONObject.readDryer(old:AmsDryer?):AmsDryer? {
    // info can be wider than 32 bits. Only bits 0..23 are needed here.
    val bits=when(val raw=opt("info")){
        is Number -> raw.toString().toLongOrNull()?.takeIf{it>=0}
        is String -> raw.removePrefix("0x").removePrefix("0X")
            .takeIf{it.all{c->c.digitToIntOrNull(16)!=null}}?.takeLast(8)?.toLongOrNull(16)
        else -> null
    }
    if(has("info") && (bits==null || bits and 15L!=3L))return null
    val stage=bits?.let{(it shr 4).toInt() and 15} ?: old?.stage ?: return null
    val sub=bits?.let{(it shr 22).toInt() and 3} ?: old?.substage ?: 0
    val settings=optJSONObject("dry_setting")
    val blockers=optJSONArray("dry_sf_reason")
    val reasons=if(has("dry_sf_reason")){
        if(blockers==null)listOf(-1) else List(blockers.length()){blockers.optInt(it,-1)}
    }else old?.reasons
    val minutes=when{
        has("dry_time")->optInt("dry_time",-1).takeIf{it in 0..4320}
        stage==0 && old?.stage!=0->null
        else->old?.minutes
    }
    val prior=old?.takeIf{it.running && stage in 1..2}
    fun setting(key:String,previous:Int?,range:IntRange)=
        if(settings?.has(key)==true)settings.optInt(key,-1).takeIf{it in range} else previous
    return AmsDryer(stage,sub,minutes,
        setting("dry_temperature",prior?.target,45..65),setting("dry_duration",prior?.hours,1..72),
        if(settings?.has("dry_filament")==true)settings.optString("dry_filament","") else prior?.material.orEmpty(),
        reasons,old?.remote==true || blockers!=null || settings!=null)
}
