package com.daxiaamu.bambumonitor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 云端耗材绑定：按 AMS 分组的槽位网格 + 官方切片软件风格的选择弹窗。

private fun cloudTint(raw:String):Color =
    runCatching{Color(android.graphics.Color.parseColor("#"+normalizeColor(raw)))}.getOrDefault(Muted)

private fun isBambuLab(spool:CloudSpool):Boolean =
    spool.note.isBlank() || spool.note.contains("拓竹官方")

/** 云端耗材分类，用于选择弹窗顶部的筛选标签。 */
private enum class CloudFilter(val label:String){ ALL("所有"), BAMBU("Bambu Lab"), UNSUPPORTED("不支持的耗材") }

@Composable internal fun CloudBindingGrid(
    app:PanelApp,
    spools:List<Spool>,
    cloud:List<CloudSpool>,
    onPick:(Spool)->Unit,
){
    if(spools.isEmpty()){
        Txt("连接打印机后可绑定本地料卷。",13,Muted)
        return
    }
    val groups=spools.groupBy{slotUnit(it.number) ?: -1}.toList().sortedBy{it.first}
    groups.forEach{(unit,list)->
        val title=if(unit==254)"外置料盘" else if(unit>=0)"AMS(${unitName(unit)})" else "其他料槽"
        Txt(title,12,Muted,true,Modifier.padding(top=4.dp))
        list.sortedBy{slotIndex(it.number)}.chunked(4).forEach{row->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                row.forEach{spool->
                    CloudSlotCard(app,spool,cloud,onPick,Modifier.weight(1f))
                }
                repeat(4-row.size){Spacer(Modifier.weight(1f))}
            }
        }
    }
}

@Composable private fun CloudSlotCard(
    app:PanelApp,
    spool:Spool,
    cloud:List<CloudSpool>,
    onPick:(Spool)->Unit,
    mod:Modifier,
){
    val cfg by app.config.collectAsState()
    val key=app.cloud.bindingKey(cfg.printer,spool.stockKey)
    val manual=cfg.cloudBindings[key]
    val automatic=if(manual==null)app.cloud.autoMatch(cfg.printer,spool,cloud) else null
    val selected=manual ?: automatic?.id
    val bound=cloud.firstOrNull{it.id==selected}
    val isManual=manual!=null
    val tint=cloudTint(bound?.color ?: spool.color)
    val ink=if(tint.luminance()>.45f)Color.Black else Color.White
    val orange=Color(0xFFFF9F2E)

    Column(mod.clip(RoundedCornerShape(8.dp))
        .background(BG.copy(.8f))
        .border(if(isManual)2.dp else 1.dp,if(isManual)orange else Line,RoundedCornerShape(8.dp))){
        Box(Modifier.fillMaxWidth()){
            // 色块完整铺满整张卡片，不被任何控件裁切
            Box(Modifier.fillMaxWidth().height(46.dp).background(tint.copy(if(bound!=null)1f else .22f)))
            // 槽位号贴左上角，型号文字贴底部
            Box(Modifier.align(Alignment.TopStart).padding(4.dp)
                .clip(RoundedCornerShape(5.dp)).padding(horizontal=4.dp,vertical=1.dp)){
                Txt(slotName(spool.number),9,if(bound!=null)ink else Muted,true)
            }
            Column(Modifier.align(Alignment.BottomCenter).padding(bottom=4.dp,start=4.dp,end=4.dp),
                horizontalAlignment=Alignment.CenterHorizontally){
                Txt(bound?.materialName?.ifBlank{spool.type} ?: spool.type.ifBlank{"空槽"},12,ink,true,
                    lines=2)
            }
        }
        Row(Modifier.fillMaxWidth().clickable{onPick(spool)}
            .padding(start=5.dp,end=2.dp,top=3.dp,bottom=3.dp),verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f)){
                bound?.netWeight?.let{ Txt("$it g",11,White,true) }
                Txt(bound?.note?.ifBlank{ "拓竹官方耗材" } ?: spool.displayLabel,9,Muted,lines=1)
            }
            IconButton(onClick={onPick(spool)},modifier=Modifier.size(22.dp)){
                Glyph(Icons.Rounded.Edit,if(isManual)orange else Muted,13,
                    "编辑 ${slotName(spool.number)} 云端耗材")
            }        }
        Box(Modifier.fillMaxWidth().height(17.dp).background(
            if(bound==null)Line else if(isManual)orange.copy(.35f) else Mint.copy(.3f)),
            contentAlignment=Alignment.Center){
            Txt(when{
                bound==null -> "未绑定"
                isManual -> "手动绑定"
                else -> "自动匹配"
            },9,if(bound==null)Muted else White,true)
        }
    }
}

@Composable internal fun CloudSpoolPicker(
    app:PanelApp,
    spool:Spool,
    cloud:List<CloudSpool>,
    close:()->Unit,
){
    val cfg by app.config.collectAsState()
    val scope=rememberCoroutineScope()
    var query by remember{mutableStateOf("")}
    var filter by remember{mutableStateOf(CloudFilter.ALL)}
    var busy by remember{mutableStateOf(false)}
    val key=app.cloud.bindingKey(cfg.printer,spool.stockKey)
    val current=cfg.cloudBindings[key]

    val visible=cloud.filter{cs->
        val byFilter=when(filter){
            CloudFilter.ALL -> true
            CloudFilter.BAMBU -> isBambuLab(cs)
            CloudFilter.UNSUPPORTED -> !isBambuLab(cs)
        }
        if(!byFilter)return@filter false
        if(query.isBlank())return@filter true
        val q=query.trim().lowercase()
        cs.label.lowercase().contains(q) || cs.materialName.lowercase().contains(q) ||
            cs.type.lowercase().contains(q) || cs.note.lowercase().contains(q)
    }

    Sheet("${slotName(spool.number)} · 选择云端耗材",close,maxWidth=560.dp){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Row(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(8.dp))
                .background(BG.copy(.8f)).border(1.dp,Line,RoundedCornerShape(8.dp))
                .padding(horizontal=9.dp),verticalAlignment=Alignment.CenterVertically){
                Glyph(Icons.Rounded.Search,Muted,16)
                Spacer(Modifier.width(7.dp))
                BasicTextField(
                    value=query,
                    onValueChange={query=it},
                    singleLine=true,
                    textStyle=TextStyle(color=White,fontSize=14.sp),
                    modifier=Modifier.weight(1f),
                    decorationBox={inner->
                        if(query.isEmpty())Txt("搜索耗材",14,Muted)
                        inner()
                    })
            }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(7.dp)){
            CloudFilter.entries.forEach{f->
                val on=f==filter
                Box(Modifier.clip(RoundedCornerShape(7.dp))
                    .background(if(on)Mint.copy(.16f) else Color.Transparent)
                    .border(1.dp,if(on)Mint else Line,RoundedCornerShape(7.dp))
                    .clickable{filter=f}.padding(horizontal=11.dp,vertical=6.dp)){
                    Txt(f.label,13,if(on)Mint else Muted,true)
                }
            }
        }
        if(current!=null){
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(Amber.copy(.12f)).border(1.dp,Amber.copy(.5f),RoundedCornerShape(8.dp))
                .clickable{
                    if(!busy)app.cloud.bind(cfg.printer,spool.stockKey,null)
                    close()
                }.padding(horizontal=10.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
                Glyph(Icons.Rounded.Close,Amber,15)
                Spacer(Modifier.width(7.dp))
                Txt("解除当前绑定",13,Amber,true,Modifier.weight(1f))
                Txt("点击解除",12,Muted)
            }
        }
        if(visible.isEmpty()){
            Hint(if(cloud.isEmpty())"云端没有可用耗材，请先点「刷新耗材」。" else "没有匹配的耗材，换个关键词或筛选条件试试。")
        }
        LazyColumn(Modifier.fillMaxWidth().height(360.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
            items(visible,key={it.id}){cloud2->
                val tint=cloudTint(cloud2.color)
                val ink=if(tint.luminance()>.45f)Color.Black else Color.White
                val picked=current!=null && current==cloud2.id
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(if(picked)Mint.copy(.14f) else BG.copy(.8f))
                    .border(1.dp,if(picked)Mint else Line,RoundedCornerShape(8.dp))
                    .clickable{
                        if(busy)return@clickable
                        busy=true
                        app.cloud.bind(cfg.printer,spool.stockKey,cloud2.id)
                        busy=false
                        close()
                    }.padding(horizontal=9.dp,vertical=7.dp),
                    verticalAlignment=Alignment.CenterVertically){
                    Box(Modifier.size(30.dp).clip(RoundedCornerShape(6.dp))
                        .background(tint.copy(if(cloud2.color.isBlank()).25f else 1f))
                        .border(1.dp,White.copy(.35f),RoundedCornerShape(6.dp)),
                        contentAlignment=Alignment.Center){
                        if(picked)Glyph(Icons.Rounded.Check,ink,16)
                    }
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)){
                        Txt(cloud2.materialName.ifBlank{"耗材 #${cloud2.id}"},14,White,true,lines=2)
                        if(cloud2.note.isNotBlank())Txt(cloud2.note,12,Muted,lines=2)
                        val meta=buildString{
                            if(cloud2.netWeight!=null)append("${cloud2.netWeight}g")
                            if(cloud2.amsId!=null){
                                if(isNotEmpty())append(" · ")
                                append(if(cloud2.amsId==254)"外置" else "AMS ${cloud2.amsId}")
                                cloud2.slotId?.let{ append(" 槽 ${it+1}") }
                            }
                        }
                        if(meta.isNotEmpty())Txt(meta,11,Muted)
                    }
                }
            }
        }
        Hint("手动绑定优先于自动匹配。选中后该槽位打印结束会按切片实际用量回写这卷云端耗材的余量。")
    }
}
