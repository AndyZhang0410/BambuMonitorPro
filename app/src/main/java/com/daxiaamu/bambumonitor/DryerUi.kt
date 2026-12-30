package com.daxiaamu.bambumonitor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable internal fun DryerSheet(unit:Int,d:AmsDryer,r:Report,block:String?,close:()->Unit,ask:(Manual.Dry)->Unit){
    var temp by remember(unit){mutableIntStateOf(45)}
    var hours by remember(unit){mutableIntStateOf(4)}
    var rotate by remember(unit){mutableStateOf(false)}
    Sheet("AMS 2 Pro · ${unitName(unit)} 仓",close){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Glyph(Icons.Rounded.LocalFireDepartment,Amber,21)
            Txt(d.status,16,Amber,modifier=Modifier.weight(1f))
            r.amsTemps[unit]?.let{Txt("仓温 ${it.roundToInt()}°C",15)}
            r.amsHumidity[unit]?.label?.let{Txt(it,15,Blue)}
        }
        if(d.idle && d.remote){
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                DrySetting("烘干温度",temp,"°C",45..65){temp=it}
                DrySetting("烘干时长",hours," 小时",1..72){hours=it}
            }
            SwitchRow("转动料盘",rotate){rotate=it}
        }else if(d.running){
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                Column(Modifier.weight(1f)){
                    Txt("剩余时间",13,Muted)
                    Txt(d.remaining ?: "—",26,White,true)
                }
                val plan=listOfNotNull(d.material.takeIf{it.isNotBlank()},d.target?.let{"$it°C"},d.hours?.let{"$it 小时"})
                if(plan.isNotEmpty())Txt(plan.joinToString(" · "),16,White,modifier=Modifier.weight(1.5f),lines=2)
            }
        }
        if(!d.remote){
            Txt("当前打印机或 AMS 固件未开放远程烘干；这里只能查看状态，请在打印机屏幕上启动或停止。",14,Muted,lines=3)
        }else if(d.idle || d.running){
            val action=if(d.running)Manual.Dry(unit) else Manual.Dry(unit,temp,hours,rotate)
            val reason=block ?: action.blocked(r)
            if(reason!=null)Txt(reason,14,Amber,lines=2)
            Action(if(d.running)"停止烘干" else "开始烘干",
                if(d.running)Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                Modifier.fillMaxWidth(),if(d.running)Amber else Mint,enabled=reason==null,filled=true){ask(action)}
        }else Txt(if(d.stage in 3..4)"请等待设备完成冷却或停止。" else "请立即查看机身提示并按设备说明处理。",15,Muted,lines=2)
    }
}

@Composable private fun RowScope.DrySetting(title:String,value:Int,suffix:String,range:IntRange,change:(Int)->Unit){
    Column(Modifier.weight(1f).background(Line,PanelButtonShape).padding(top=8.dp),
        horizontalAlignment=Alignment.CenterHorizontally){
        Txt(title,13,Muted)
        Row(verticalAlignment=Alignment.CenterVertically){
            IconButton(onClick={change(value-1)},enabled=value>range.first){
                Glyph(Icons.Rounded.Remove,if(value>range.first)White else Muted,22,"降低$title")
            }
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center){Txt("$value$suffix",19,White,true)}
            IconButton(onClick={change(value+1)},enabled=value<range.last){
                Glyph(Icons.Rounded.Add,if(value<range.last)White else Muted,22,"增加$title")
            }
        }
    }
}
