package com.daxiaamu.bambumonitor

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable internal fun AmsClimateValues(r:Report,unit:Int,setting:AmsClimateSetting,
    sensors:List<Device>,readings:Map<String,Reading>,tall:Boolean,open:()->Unit){
    val external=unit==254
    val effective=if(external)setting.copy(mode=AmsClimateMode.XIAOMI) else setting
    val sensor=sensors.firstOrNull{it.key==effective.sensorKey}
    val climate=readings[effective.sensorKey]?.climate
    val stale=readings[effective.sensorKey]?.unconfirmed==true
    val iconSize=if(tall)22 else 18
    val textSize=if(tall)19 else 15
    @Composable fun Badge(label:String,tint:Color){
        Txt(label,10,tint,true,Modifier.clip(RoundedCornerShape(4.dp))
            .background(tint.copy(alpha=.14f)).padding(horizontal=4.dp,vertical=2.dp))
    }
    @Composable fun Value(label:String,temp:Double?,humidity:AmsHumidity?,tint:Color,offline:Boolean=false){
        Row(Modifier.clip(RoundedCornerShape(7.dp)).background(Color.Black.copy(alpha=.18f))
            .padding(horizontal=5.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(4.dp)){
            Badge(label,tint)
            if(temp!=null || humidity!=null){
                if(temp!=null){
                    Glyph(Icons.Rounded.Thermostat,if(offline)Muted else Amber,iconSize)
                    Txt("${temp.roundToInt()}°",textSize,if(offline)Muted else White)
                }
                if(humidity!=null){
                    Glyph(Icons.Rounded.WaterDrop,if(offline)Muted else Blue,iconSize)
                    Txt(humidity.label ?: "湿度 —",textSize,if(offline)Muted else White)
                }
            }else Txt("—",textSize,Muted)
        }
    }
    if(!external && (effective.mode==AmsClimateMode.AMS || effective.mode==AmsClimateMode.BOTH)){
        Value("AMS",r.amsTemps[unit],r.amsHumidity[unit],Mint)
    }
    if(effective.mode==AmsClimateMode.XIAOMI || effective.mode==AmsClimateMode.BOTH){
        val h=climate?.humidity?.let{AmsHumidity(it.roundToInt(),null)}
        Value("XIAOMI",climate?.temperature,h,Blue,stale || sensor==null)
    }
    IconButton(onClick=open,modifier=Modifier.size(if(tall)34.dp else 30.dp)){
        Glyph(Icons.Rounded.Tune,Muted,if(tall)21 else 18,"设置 ${unitName(unit)} 温湿度显示")
    }
}

@Composable internal fun AmsClimateSheet(unit:Int,current:AmsClimateSetting,sensors:List<Device>,
    readings:Map<String,Reading>,close:()->Unit,save:(AmsClimateSetting)->Unit,refresh:(Device)->Unit){
    val external=unit==254
    var selected by remember(unit,current){mutableStateOf(if(external)current.copy(mode=AmsClimateMode.XIAOMI) else current)}
    val valid=sensors.any{it.key==selected.sensorKey}
    Sheet("${unitName(unit)} · 温湿度显示",close){
        Txt(if(external)"外置料盘没有 AMS 温湿度传感器，请选择一个智能温湿度计。设置只影响耗材页显示。"
            else "每个 AMS 可独立选择温湿度来源。设置只影响耗材页显示，不改变打印机烘干控制。",14,Muted,lines=3)
        if(!external)Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(7.dp)){
            AmsClimateMode.entries.forEach{mode->
                val chosen=selected.mode==mode
                Row(Modifier.fillMaxWidth().clip(PanelButtonShape)
                    .background(if(chosen)Mint.copy(alpha=.16f) else Color.Black.copy(alpha=.2f))
                    .border(1.dp,if(chosen)Mint else Line,PanelButtonShape)
                    .selectable(chosen,role=Role.RadioButton){
                        selected=selected.copy(mode=mode)
                    }.padding(horizontal=12.dp,vertical=10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Glyph(if(chosen)Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                        if(chosen)Mint else Muted,20)
                    Txt(mode.label,16,if(chosen)Mint else White,chosen,Modifier.weight(1f))
                }
            }
        }
        if(external || selected.mode!=AmsClimateMode.AMS){
            Txt("选择智能设备中的温湿度计",14,White,true,Modifier.padding(top=4.dp))
            if(sensors.isEmpty())Hint("还没有可用的温湿度计，请先到“智能设备”页面添加。")
            else Column(Modifier.fillMaxWidth().heightIn(max=250.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(7.dp)){
                sensors.forEach{d->
                    val chosen=selected.sensorKey==d.key
                    val reading=readings[d.key]
                    val c=reading?.climate
                    Row(Modifier.fillMaxWidth().clip(PanelCardShape)
                        .background(if(chosen)Mint.copy(alpha=.14f) else Color.Black.copy(alpha=.2f))
                        .border(1.dp,if(chosen)Mint else Line,PanelCardShape)
                        .selectable(chosen,role=Role.RadioButton){selected=selected.copy(sensorKey=d.key)}
                        .padding(10.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Glyph(Icons.Rounded.Sensors,if(chosen)Mint else Blue,22)
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            Txt(d.name.ifBlank{"温湿度计"},15,White,chosen,modifier=Modifier.basicMarquee())
                            Txt(buildString{
                                append(d.route.label)
                                if(c!=null)append(" · ").append(c.tempText).append("°C · ").append(c.rhText).append("%")
                                else append(" · ").append(reading?.note ?: "等待读取")
                            },12,if(reading?.unconfirmed==true)Amber else Muted,modifier=Modifier.basicMarquee())
                        }
                        IconButton(onClick={refresh(d)},enabled=reading?.busy!=true){
                            Glyph(Icons.Rounded.Refresh,if(reading?.busy==true)Muted else Mint,18,"刷新 ${d.name}")
                        }
                        if(chosen)Glyph(Icons.Rounded.Check,Mint,20)
                    }
                }
            }
            Hint("为节省流量，智能温湿度计通常每分钟刷新一次；也可在列表中单独刷新。")
        }
        Action("保存",Icons.Rounded.Check,Modifier.fillMaxWidth(),Mint,valid,filled=true){save(selected)}
    }
}
