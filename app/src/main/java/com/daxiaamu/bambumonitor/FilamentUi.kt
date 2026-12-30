package com.daxiaamu.bambumonitor

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@Composable internal fun SpoolGauge(spool:Spool?,color:Color,tall:Boolean,mod:Modifier,compact:Boolean=false){
    val percent=spool?.remainingPercent
    Box(mod,contentAlignment=Alignment.Center){
        Canvas(Modifier.fillMaxSize()){
            val r=size.minDimension*.47f
            val ring=r*.33f
            val radius=r-ring/2
            val start=center-Offset(radius,radius)
            val d=Size(radius*2,radius*2)
            val hue=if(color.luminance()<.04f)White.copy(alpha=.36f).compositeOver(color) else color
            // Keep the unfilled arc in the same hue, including at zero remaining.
            val clear=spool?.transparent==true
            val used=if(spool==null)Line else hue.copy(alpha=if(clear).23f else .36f).compositeOver(BG)
            drawCircle(BG,r)
            drawCircle(used,radius,style=Stroke(ring))
            if(clear && percent!=null && percent>0){
                val sweep=percent*3.6f
                val cell=r/10
                val tiles=Path()
                for(x in -10..9)for(y in -10..9)if((x+y)%2==0){
                    tiles.addRect(Rect(center+Offset(x*cell,y*cell),Size(cell,cell)))
                }
                clipPath(tiles){
                    drawArc(White.copy(.38f),-90f,sweep,false,start,d,style=Stroke(ring))
                }
                drawArc(hue.copy(.33f),-90f,sweep,false,start,d,style=Stroke(ring))
                for(edge in listOf(r,r-ring)){
                    drawArc(White.copy(.65f),-90f,sweep,false,center-Offset(edge,edge),
                        Size(edge*2,edge*2),style=Stroke(r*.014f))
                }
                if(percent<100){
                    for(angle in listOf(-90f,sweep-90f)){
                        val rad=Math.toRadians(angle.toDouble())
                        val v=Offset(kotlin.math.cos(rad).toFloat(),kotlin.math.sin(rad).toFloat())
                        drawLine(White.copy(.83f),center+v*(r-ring),center+v*r,r*.017f)
                    }
                }
            }else if(percent!=null && percent>0){
                drawArc(hue,-90f,percent*3.6f,false,start,d,style=Stroke(ring))
                repeat(4){i->
                    val a=radius+ring*(i-1.5f)*.22f
                    drawArc(Color.Black.copy(.12f),-90f,percent*3.6f,false,center-Offset(a,a),
                        Size(a*2,a*2),style=Stroke(r*.012f))
                }
                drawArc(White.copy(.35f),-90f,percent*3.6f,false,center-Offset(r,r),Size(r*2,r*2),style=Stroke(1.dp.toPx()))
            }else if(percent==null && spool!=null){
                repeat(24){drawArc(hue,it*15f-90,8f,false,start,d,style=Stroke(ring))}
            }
        }
        Txt(percent?.let{"$it%"}?:"—",if(compact)14 else if(tall)22 else 17,if(percent!=null && percent<=10)Amber else White,true)
    }
}

@Composable internal fun StockButton(s:Spool?,tall:Boolean,online:Boolean,compact:Boolean=false,short:Boolean=false,open:()->Unit){
    val g=s?.remainingGrams
    val estimate=s?.local?.estimated ?: (s?.grams==null)
    val label=when {
        s==null -> "—"
        g==null -> "设置克数"
        else -> (if(estimate)"≈" else "")+"${g.roundToInt()} g"
    }
    Box(Modifier.fillMaxWidth().height(if(tall)54.dp else if(short)38.dp else 44.dp).clip(PanelButtonShape)
        .background(BG.copy(.67f)).clickable(enabled=s!=null && online,role=Role.Button,onClick=open)
        .semantics{if(s!=null)contentDescription="编辑${slotName(s.number)}余量"},
        contentAlignment=Alignment.Center){
        Txt(label,if(compact)14 else if(tall)19 else 16,if(s==null)Muted else if(s.local!=null)Mint else Blue)
    }
}

@Composable internal fun ManualMappingEditor(app:PanelApp,r:Report,close:()->Unit){
    val book=remember{app.bambu.stock} ?: return
    val live=remember(r){book.decorate(r)}
    val items=remember(r){book.usageMappings(live).filter{it.slot==null}}
    val choices=remember{items.map{it.id}.toSet()}
    var selected by remember{ mutableStateOf(mapOf<Int,Int>()) }
    var notice by remember{mutableStateOf("")}
    val candidates=live.slots.filter{it.number==254 || (slotUnit(it.number)!=null && live.hasReel(it.number))}
        .sortedBy{it.number}
    val ready=items.isNotEmpty() && selected.keys==choices
    var activeId by remember{ mutableStateOf(items.firstOrNull()?.id ?: -1) }
    val active=items.firstOrNull{it.id==activeId} ?: items.firstOrNull()
    val orange=Color(0xFFFF9F2E)
    fun tint(raw:String)=runCatching{Color(android.graphics.Color.parseColor("#"+normalizeColor(raw)))}.getOrDefault(Muted)
    val groups=candidates.groupBy{slotUnit(it.number)}.toList().sortedBy{it.first}
    Sheet("选择模型耗材",close){
        Txt("先选模型颜色，再选择供料槽。颜色、槽号和材质与切片软件保持一致。",15,White,lines=2)
        if(items.isEmpty())Hint("当前没有待映射耗材。")
        if(items.size>1)Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(7.dp)){
            items.forEach{item->
                val chosen=selected[item.id]
                Row(Modifier.clip(PanelButtonShape)
                    .background(if(item.id==active?.id)White.copy(.12f) else BG.copy(.67f))
                    .border(1.dp,if(item.id==active?.id)orange else Line,PanelButtonShape)
                    .clickable{activeId=item.id}.padding(7.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                    Box(Modifier.size(17.dp).clip(CircleShape).background(tint(item.color))
                        .border(1.dp,White.copy(.4f),CircleShape))
                    Txt(item.material.ifBlank{"颜色 ${item.id}"},13,White,true)
                    if(chosen!=null)Glyph(Icons.Rounded.Check,orange,15)
                }
            }
        }
        active?.let{item->
            Row(Modifier.fillMaxWidth().padding(top=4.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(9.dp)){
                Box(Modifier.size(30.dp).clip(RoundedCornerShape(7.dp)).background(tint(item.color))
                    .border(1.dp,White.copy(.4f),RoundedCornerShape(7.dp)))
                Txt(item.material.ifBlank{"模型颜色 ${item.id}"},17,White,true,Modifier.weight(1f))
                selected[item.id]?.let{Txt("已选 ${slotName(it)}",13,orange,true)}
            }
            groups.forEach{(unit,spools)->
                Column(verticalArrangement=Arrangement.spacedBy(5.dp)){
                    Txt(if(unit==254)"外置料盘" else if(unit!=null)"AMS(${unit+1})" else "其他料槽",12,Muted,true)
                    spools.chunked(4).forEach{row->
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                            row.forEach{spool->
                                val isActive=selected[item.id]==spool.number
                                val ink=if(tint(spool.color).luminance()>.45f)Color.Black else Color.White
                                Column(Modifier.weight(1f).clip(RoundedCornerShape(7.dp))
                                    .background(if(isActive)orange.copy(.14f) else BG.copy(.8f))
                                    .border(2.dp,if(isActive)orange else Line,RoundedCornerShape(7.dp))
                                    .clickable{selected=selected+(item.id to spool.number);notice=""}){
                                    Box(Modifier.fillMaxWidth().height(29.dp)
                                        .background(tint(spool.color).copy(if(spool.color.isBlank()).25f else 1f)),
                                        contentAlignment=Alignment.Center){
                                        if(isActive)Glyph(Icons.Rounded.Check,ink,18)
                                    }
                                    Box(Modifier.fillMaxWidth().height(27.dp).background(Line),
                                        contentAlignment=Alignment.Center){Txt(slotName(spool.number),14,White,true)}
                                    Box(Modifier.fillMaxWidth().height(25.dp),contentAlignment=Alignment.Center){
                                        Txt(spool.type.ifBlank{"—"},11,Muted,true)
                                    }
                                }
                            }
                            repeat(4-row.size){Spacer(Modifier.weight(1f))}
                        }
                    }
                }
            }
        }
        if(candidates.isEmpty())Hint("没有可用料槽，请先确认 AMS 已识别到耗材。")
        if(notice.isNotBlank())Txt(notice,14,Amber,lines=3)
        Hint("同一料槽不能同时分配给两种模型颜色。若后续发生同色自动续料，软件仍会按打印机实际上报的切换槽位继续分段扣料。")
        Action("保存并补扣用量",Icons.Rounded.Check,Modifier.fillMaxWidth(),orange,ready,filled=true){
            try{
                book.mapManually(live,selected)
                close()
            }catch(e:IllegalArgumentException){notice=e.message ?: "映射无效，请重新选择"}
        }
    }
}

@Composable internal fun StockEditor(app:PanelApp,r:Report,spool:Spool,demo:Boolean,block:String?,
    simulate:(Spool)->Unit,close:()->Unit){
    val book=remember{app.bambu.stock}
    val cfg by app.config.collectAsState()
    val cloud by app.cloud.state.collectAsState()
    val live=r.slots.find{it.number==spool.number}
    val external=spool.number==254
    val loggedIn=cfg.cloudToken.isNotBlank()
    var picking by remember{mutableStateOf(false)}
    var manual by remember{mutableStateOf(false)}
    LaunchedEffect(external,loggedIn){if(external && loggedIn)app.cloud.loadSpools()}
    var total by remember{mutableStateOf((spool.local?.total ?: spool.capacity ?: maxOf(1000,spool.grams?:0)).toString())}
    var left by remember{mutableStateOf(spool.remainingGrams?.roundToInt()?.toString().orEmpty())}
    var material by remember{mutableStateOf(spool.type)}
    var color by remember{mutableStateOf(spool.color.ifBlank{"FFFFFF"})}
    var notice by remember{mutableStateOf("")}
    var sending by remember{mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val capacity=total.toIntOrNull()?:0
    val grams=left.toIntOrNull()?:-1
    val valid=capacity in 1..10000 && grams in 0..capacity &&
        (!external || (material.isNotBlank() && color.matches(Regex("[0-9A-Fa-f]{6}"))))
    val same=live!=null && live.stockKey==spool.stockKey && (external || r.hasReel(spool.number))
    val sync=same && r.canWriteWeight(spool)
    val canSend=sync && block==null && valid && grams>0 && (!spool.rfid || (capacity==spool.capacity && grams<=1000))
    fun save(value:Stock?){
        try{
            if(demo)simulate(spool.copy(type=material,color=color,local=value))
            else if(external)app.bambu.calibrateExternal(book,spool,material,color,value)
            else app.bambu.calibrate(book,spool,value)
            close()
        }catch(e:DeviceError){notice=e.detail}
    }
    Sheet("${slotName(spool.number)}  ${spool.displayLabel} · 耗材余量",{if(!sending)close()}){
        val source=when{
            external -> "外置料盘由本机管理；打印机通常不上报材质和余量。使用外置料架打印时按切片用量扣减。"
            spool.local!=null -> "本机管理 · 按切片和进度估算，换卷后请重新设置"
            spool.grams!=null -> "设备同步 · 已上报 ${spool.grams} g"
            spool.remain in 0..100 -> "设备上报 ${spool.remain}% · 保存后改由本机估算"
            else -> "填写耗材净重，不含空盘。保存后按打印用量扣减。"
        }
        Hint(source)
        if(external && loggedIn){
            val available=CloudSpoolMatcher.unoccupied(cfg.printer,r.slots,cfg.cloudBindings,cloud.spools)
            val selectedId=cfg.cloudBindings[app.cloud.bindingKey(cfg.printer,EXTERNAL_STOCK_KEY)]
            val selected=cloud.spools.firstOrNull{it.id==selectedId}
            if(selected!=null)Txt("当前绑定：${selected.label}",14,Mint,lines=3)
            Action(if(picking)"收起云端列表" else if(cloud.busy)"正在读取云端…" else "从拓竹云端选择耗材",
                Icons.Rounded.CloudDownload,Modifier.fillMaxWidth(),Mint,!sending && !cloud.busy){picking=!picking}
            if(picking){
                if(available.isEmpty())Hint("没有未占用的云端耗材。请在拓竹 App 新增外置耗材，或确认它未绑定到 AMS。")
                else Column(Modifier.fillMaxWidth().heightIn(max=240.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(6.dp)){
                    available.forEach{item->
                        Row(Modifier.fillMaxWidth().clip(PanelButtonShape).background(Line)
                            .clickable(enabled=!sending && !cloud.busy){
                                sending=true;notice="";picking=false
                                scope.launch{
                                    try{
                                        app.cloud.selectExternal(cfg.printer,spool,item.id)
                                        close()
                                    }catch(e:CancellationException){throw e}
                                    catch(e:Exception){notice=if(e is DeviceError)e.detail else "云端选择未完成，请重试"}
                                    finally{sending=false}
                                }
                            }.padding(12.dp),verticalAlignment=Alignment.CenterVertically,
                            horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            val hex=item.color.trim().removePrefix("#").removePrefix("0x")
                                .filter{it.isLetterOrDigit()}.uppercase()
                            val tint=runCatching{Color(android.graphics.Color.parseColor("#"+hex))}.getOrDefault(Muted)
                            Box(Modifier.size(28.dp).clip(RoundedCornerShape(7.dp)).background(tint)
                                .border(1.dp,White.copy(alpha=.45f),RoundedCornerShape(7.dp)))
                            Column(Modifier.weight(1f)){
                                Txt(item.label,14,White,false,lines=3)
                                Txt(if(hex.isNotBlank())"颜色 #$hex" else "颜色未知",12,Muted)
                            }
                        }
                    }
                }
            }
            if(cloud.message.isNotBlank())Txt(cloud.message,13,Muted,lines=3)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                Action("刷新云端列表",Icons.Rounded.Refresh,Modifier.weight(1f),Blue,!sending && !cloud.busy){
                    scope.launch{app.cloud.loadSpools()}
                }
                Action(if(manual)"收起手动填写" else "手动填写（备用）",Icons.Rounded.Edit,Modifier.weight(1f),Muted,!sending){manual=!manual}
            }
        }
        if(external && (!loggedIn || manual)){
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)){
                Field("材质（如 PLA）",material,mod=Modifier.weight(1f)){if(!sending)material=it.trim().take(40)}
                Field("颜色 RRGGBB",color,mod=Modifier.weight(1f)){if(!sending)color=it.filter{c->c.isLetterOrDigit()}.take(6).uppercase()}
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(12.dp)){
            Field("满卷净重 (g)",total,numeric=true,mod=Modifier.weight(1f)){if(!sending)total=it.filter{c->c in '0'..'9'}.take(5)}
            Field("当前剩余 (g)",left,numeric=true,mod=Modifier.weight(1f)){if(!sending)left=it.filter{c->c in '0'..'9'}.take(5)}
        }
        when{
            !same -> Txt("料卷已变化，请重新选择",14,Amber)
            notice.isNotEmpty() -> Txt(notice,14,Amber,lines=2)
            !valid -> Txt(if(external)"请填写材质、6 位颜色；满卷为 1–10000 克，剩余为 0 到满卷克数"
                else "满卷为 1–10000 克，剩余可填 0 到满卷克数",14,Amber,lines=2)
            sync && block!=null -> Txt("设备空闲后可写入，当前可保存到本机",14,Muted)
            sync && !canSend -> Txt(if(grams==0)"余量为 0 时仅可保存到本机" else "RFID 写入需保持原满卷净重，余量最多 1000 克",14,Muted,lines=2)
        }
        if(!external || !loggedIn || manual) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            if(spool.local!=null)Action(if(!external && (spool.deviceGrams!=null || spool.remain>=0))"跟随设备" else "清除记录",
                Icons.Rounded.Refresh,Modifier.weight(1f),Blue,same && !sending){save(null)}
            if(sync)Action(if(sending)"核对中" else "写入设备",Icons.Rounded.Sync,Modifier.weight(1f),Blue,canSend && !sending){
                sending=true
                notice=""
                scope.launch{
                    try{
                        if(demo)simulate(spool.copy(capacity=capacity,grams=grams,local=null))
                        else app.bambu.writeWeight(book,spool,capacity,grams)
                        close()
                    }catch(e:CancellationException){throw e}
                    catch(e:Exception){notice=if(e is DeviceError)e.detail else "写入未确认，请检查设备状态"}
                    finally{sending=false}
                }
            }
            Action("本机保存",Icons.Rounded.Check,Modifier.weight(1f),enabled=same && valid && !sending,filled=true){
                save(Stock(capacity,grams.toDouble()))
            }
        }
    }
}
