package com.daxiaamu.bambumonitor

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val readTimeFormat=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT)

data class Climate(val temperature:Double?=null,val humidity:Double?=null,
                   val readAt:Long=System.currentTimeMillis(),val issue:String="",
                   val showTemperature:Boolean=true,val showHumidity:Boolean=true){
    val available get()=temperature!=null || humidity!=null
    val tempText get()=temperature?.let{String.format(Locale.ROOT,"%.1f",it)} ?: "—"
    val rhText get()=humidity?.let{String.format(Locale.ROOT,"%.1f",it).removeSuffix(".0")} ?: "—"
    val compact get()=when{
        !showHumidity -> "$tempText°C"
        !showTemperature -> "$rhText%"
        else -> "$tempText°C   $rhText%"
    }
    val timeLabel get()=if(available)
        "更新于 "+Instant.ofEpochMilli(readAt).atZone(ZoneId.systemDefault()).format(readTimeFormat)
        else ""
}

private fun parseClimate(d:Device,rows:List<JSONObject>):Climate{
    val spec=requireNotNull(d.meter)
    val same=rows.filter{it.optString("did")==d.id && it.optInt("siid")==spec.service}
    fun measure(id:Int,range:ClosedFloatingPointRange<Double>):Double?{
        val row=same.singleOrNull{it.optInt("piid")==id && it.optInt("code",-1)==0} ?: return null
        return row.opt("value")?.toString()?.toDoubleOrNull()?.takeIf{it.isFinite() && it in range}
    }
    val t=measure(spec.temperature,-100.0..150.0)
    val h=measure(spec.humidity,0.0..100.0)
    val problem=when{
        t==null && h==null -> "暂无数据，请检查米家或蓝牙网关"
        t==null -> "温度暂无数据"
        h==null -> "湿度暂无数据"
        else -> ""
    }
    return Climate(t,h,issue=problem)
}

// BLE devices may only report through a gateway. Ask for the latest cloud values
// together, without waking or sending commands to individual devices.
internal fun readClimates(devices:List<Device>,get:(JSONObject)->JSONArray):Map<String,Climate>{
    val output=mutableMapOf<String,Climate>()
    val meters=devices.filter{it.route==Route.MI && it.isMeter}.distinctBy{it.id}
    for(d in meters)if(d.meter==null)output[d.key]=Climate(issue="该型号暂无温湿度规格")
    for(group in meters.filter{it.meter!=null}.chunked(8)){
        val params=JSONArray()
        for(d in group){
            val spec=requireNotNull(d.meter)
            for(pi in listOf(spec.temperature,spec.humidity)){
                params.put(json("did" to d.id,"siid" to spec.service,"piid" to pi))
            }
        }
        val rows=try{get(json("params" to params,"datasource" to 1)).objects()}
        catch(e:java.util.concurrent.CancellationException){throw e}
        catch(e:Exception){
            for(d in group)output[d.key]=Climate(issue=e.explain())
            continue
        }
        for(d in group)output[d.key]=parseClimate(d,rows)
    }
    return output
}
