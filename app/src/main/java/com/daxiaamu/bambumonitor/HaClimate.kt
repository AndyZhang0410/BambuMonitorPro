package com.daxiaamu.bambumonitor

import org.json.JSONObject
import java.util.concurrent.CancellationException

private val entityId=Regex("sensor[.][a-z0-9_]+")
private val temperatureUnits=setOf("°C","℃","°F","℉","K")
private val humidityUnits=setOf("%","%RH","% RH")
private fun JSONObject.unit()=optString("unit_of_measurement").trim().uppercase()
private fun JSONObject.measurement(id:String):String? {
    if(!entityId.matches(id))return null
    val attr=optJSONObject("attributes") ?: return null
    return when(val type=attr.optString("device_class")){
        "temperature","humidity" -> type
        "","null" -> when{
            attr.unit() in temperatureUnits -> "temperature"
            attr.unit() in humidityUnits && id.split('_','.').any{it in listOf("humidity","rh","hum")} -> "humidity"
            else -> null
        }
        else -> null
    }
}

internal data class HaSensor(val id:String,val name:String,val type:String)
internal fun Device.withSensors(t:String,h:String)=copy(id=t.ifEmpty{h},model=listOf(t,h).filter{it.isNotEmpty()}.joinToString(" · "),
    haTemperature=t,haHumidity=h)

// The states API exposes entities, not physical device IDs. Suggest a pair only
// for exact sibling suffixes and let the user inspect or change either binding.
internal class HaCatalog(rows:List<JSONObject>){
    private val states=rows.associateBy{it.optString("entity_id")}
    private fun name(id:String)=states[id]?.optJSONObject("attributes")?.optString("friendly_name")?.takeIf{it.isNotBlank()} ?: id
    val sensors=states.mapNotNull{(id,row)->row.measurement(id)?.let{HaSensor(id,name(id),it)}}.sortedBy{it.name}
    val devices:List<Device>
    init {
        val choices=states.keys.filter{it.substringBefore('.') in setOf("light","switch","fan","input_boolean")}
            .map{Device(name=name(it),route=Route.HA,id=it,model=it)}.toMutableList()
        val humidity=sensors.filter{it.type=="humidity"}.map{it.id}.toMutableSet()
        for(s in sensors.filter{it.type=="temperature"}){
            val sibling=s.id.removeSuffix("_temperature")+"_humidity"
            val h=if(s.id.endsWith("_temperature") && humidity.remove(sibling))sibling else ""
            val label=if(h.isBlank())s.name else s.name.removeSuffix("Temperature").removeSuffix("温度").trimEnd(' ','-','_').ifBlank{s.name}
            choices+=Device(name=label,route=Route.HA).withSensors(s.id,h)
        }
        for(h in humidity)choices+=Device(name=name(h),route=Route.HA).withSensors("",h)
        devices=choices.sortedBy{it.name}
    }
    fun preview(d:Device)=readHaClimate(d){states[it]}
}

internal fun readHaClimate(d:Device,get:(String)->JSONObject?):Climate {
    require(d.route==Route.HA && d.isMeter)
    val issues=mutableListOf<String>()
    fun read(id:String,type:String,label:String):Double?{
        if(id.isEmpty())return null
        if(!entityId.matches(id))throw DeviceError("实体编号无效")
        val row=try{get(id)}catch(e:CancellationException){throw e}
            catch(e:Exception){issues+=label+e.explain();return null}
        if(row==null || row.optString("entity_id")!=id || row.measurement(id)!=type){
            issues+=label+"实体不可用"
            return null
        }
        val raw=row.optString("state").toDoubleOrNull()?.takeIf{it.isFinite()}
        if(raw==null){issues+=label+"暂无数据";return null}
        val unit=row.getJSONObject("attributes").unit()
        val value=if(type=="humidity"){
            raw.takeIf{(unit.isEmpty() || unit in humidityUnits) && it in 0.0..100.0}
        }else when(unit){
            "°C","℃" -> raw
            "°F","℉" -> (raw-32)*5/9
            "K" -> raw-273.15
            else -> null
        }?.takeIf{it.isFinite() && it>=-273.15}
        if(value==null)issues+=label+"单位或数值异常"
        return value
    }
    val t=read(d.haTemperature,"temperature","温度")
    val h=read(d.haHumidity,"humidity","湿度")
    return Climate(t,h,issue=issues.distinct().joinToString(" · "),
        showTemperature=d.haTemperature.isNotEmpty(),showHumidity=d.haHumidity.isNotEmpty())
}
