package com.daxiaamu.bambumonitor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

// Filament mass tracks wound cross-sectional area, not outer radius.
internal fun coilRadius(percent:Int):Float {
    val core=.36f
    return kotlin.math.sqrt(core*core+(1f-core*core)*percent.coerceIn(0,100)/100f)
}

internal fun Report.hasReel(n:Int)=when{
    n==254 -> slots.any{it.number==n && (it.local!=null || it.type.isNotBlank() || (it.grams?:0)>0 || it.remain>0)}
    n in 0..15 -> trayMask?.let{it and (1 shl n)!=0} ?: present(n)
    else -> slotUnit(n)!=null && slots.any{it.number==n && (it.type.isNotBlank() || it.rfid || (it.grams?:0)>0 || it.remain>0)}
}

data class Stock(val total:Int,val left:Double,val estimated:Boolean=false) {
    init{require(total in 1..10000 && left in 0.0..total.toDouble())}
    val percent get()=(left*100/total).roundToInt().coerceIn(0,100)
}
internal fun normalizeColor(raw:String):String {
    val s=raw.trim().removePrefix("#").removePrefix("0x").filter{it.isLetterOrDigit()}.uppercase()
    return when{
        s.length>=8 && s.all{it in '0'..'9' || it in 'A'..'F'} -> s.take(6)
        s.length==6 -> s
        s.length==3 && s.all{it in '0'..'9' || it in 'A'..'F'} -> s.map{"$it$it"}.joinToString("")
        else -> s.take(6)
    }
}
internal fun normalizeMaterialType(raw:String)=raw.trim().uppercase().replace(" ","")
private fun materialFamily(t:String)=t.substringBefore('-').substringBefore('_').substringBefore('+')
// Return a match strength: 2 = exact material, 1 = same base family (PLA vs PLA-CF).
internal fun materialMatchScore(materialType:String,materialColor:String,spoolType:String,spoolColor:String):Int? {
    val mt=normalizeMaterialType(materialType); val st=normalizeMaterialType(spoolType)
    if(mt.isBlank() || st.isBlank())return null
    val typeScore=when{
        mt==st -> 2
        materialFamily(mt)==materialFamily(st) -> 1
        else -> return null
    }
    val mc=normalizeColor(materialColor); val sc=normalizeColor(spoolColor)
    if(mc.isBlank() || sc.isBlank() || mc!=sc)return null
    return typeScore
}
internal const val EXTERNAL_STOCK_KEY="external-slot-254"
// A single slice filament can be fed by successive physical rolls when AMS
// automatic backup switches to another identical roll mid-print.
private data class SupplyRun(val slot:Int,val start:Int)
internal val Spool.stockKey get()=when{
    number==254 -> EXTERNAL_STOCK_KEY
    uid.isNotBlank() -> "tag-$uid"
    else -> "slot-$number-${type.uppercase()}-${color.uppercase()}"
}
internal val Spool.deviceGrams get()=grams?.toDouble() ?: capacity?.let{if(remain in 0..100)it*remain/100.0 else null}
internal val Spool.remainingGrams get()=local?.left ?: deviceGrams
internal val Spool.remainingPercent get()=local?.percent ?: if(grams!=null && capacity!=null)
    (grams*100.0/capacity).roundToInt().coerceIn(0,100) else remain.takeIf{it in 0..100}
internal fun Report.canWriteWeight(s:Spool)=editWeight && (!s.rfid || editRfid) &&
    s.type.isNotBlank() && hasReel(s.number) && slotUnit(s.number)!=null
internal fun weightPacket(r:Report,s:Spool,total:Int,left:Int,sequence:String):String {
    val live=r.slots.single{it.number==s.number}
    require(r.canWriteWeight(live) && live.stockKey==s.stockKey && r.idleBlock==null)
    require(total in 1..10000 && left in 1..total && (!live.rfid || (total==live.capacity && left<=1000)))
    return json("print" to json("command" to "set_filament_weight","sequence_id" to sequence,
        "ams_id" to requireNotNull(slotUnit(s.number)),"slot_id" to slotIndex(s.number),"total" to total,"remain" to left,"src_id" to 1)).toString()
}

// The stock and its consumption watermark are one persisted snapshot per printer.
// No network write is triggered by the estimator.
internal class FilamentBook(raw:String?=null,private val save:(String)->Unit={}){
    private val stocks=mutableMapOf<String,Stock>()
    private val cloudNotes=mutableMapOf<String,String>()
    private val cloudModels=mutableMapOf<String,String>()
    private var externalType=""
    private var externalColor=""
    private var job=""
    private var task=""
    private var inProgress=false
    private var high=0
    private var portions=listOf<Portion>()
    private val charged=mutableMapOf<Int,Int>()
    private val cloudCharged=mutableMapOf<String,Int>()
    private val calibrated=mutableMapOf<String,Int>()
    private val materialHints=mutableMapOf<Int,Pair<String,String>>()
    private val supplyRuns=mutableMapOf<Int,MutableList<SupplyRun>>()
    private val exhausted=mutableSetOf<String>()
    private var observedSlot:Int?=null
    private var mapping=listOf<Int>()
    private var plate:Int?=null
    // Retain only a plan acknowledged by a matching print in this session.
    @Volatile internal var confirmedPlan:PrintPlan?=null
        private set
    private var localPlan:Pair<PrintPlan,List<Portion>>?=null
    private var sent=0L
    private var previous=""
    private var lastName=""
    private var lastNameHash=""
    private var token=0L
    private var ended=false
    private var start:Long?=null
    private var dirty=false
    init{
        if(raw!=null)runCatching {
            val o=JSONObject(raw)
            o.optJSONArray("stocks").objects().forEach{
                stocks[it.getString("key")]=Stock(it.getInt("total"),it.getDouble("left"),it.optBoolean("estimate"))
                calibrated[it.getString("key")]=it.optInt("baseline")
            }
            inProgress=o.optBoolean("running")
            start=o.optLong("start").takeIf{it>0}
            high=o.optInt("percent").coerceIn(0,100)
            job=o.optString("job")
            task=o.optString("task")
            plate=o.optInt("plate",-1).takeIf{it>=0}
            observedSlot=o.optInt("slot",-1).takeIf{it==254 || slotUnit(it)!=null}
            mapping=o.optJSONArray("map")?.let{a->List(a.length()){a.optInt(it,-1)}}.orEmpty()
            portions=o.optJSONArray("bill").objects().map{item->
                Portion.read(item).also{charged[it.id]=item.optInt("paid")}
            }
            o.optJSONObject("cloud_paid")?.let{ paid->
                paid.keys().asSequence().forEach{ key->cloudCharged[key]=paid.optInt(key).coerceIn(0,100) }
            }
                o.optJSONObject("cloud_notes")?.let{ notes->
                    notes.keys().asSequence().forEach{ key->cloudNotes[key]=notes.optString(key) }
                }
                o.optJSONObject("cloud_models")?.let{ models->
                    models.keys().asSequence().forEach{ key->cloudModels[key]=models.optString(key) }
                }
            o.optJSONObject("runs")?.let{ all->
                for(rawId in all.keys()){
                    val id=rawId.toIntOrNull()?:continue
                    val arr=all.optJSONArray(rawId)?:continue
                    val list=ArrayList<SupplyRun>()
                    for(i in 0 until arr.length()){
                        val item=arr.optJSONObject(i)?:continue
                        val slot=item.optInt("slot",-1)
                        if(slot>=0)list+=SupplyRun(slot,item.optInt("start",0).coerceIn(0,100))
                    }
                    if(list.isNotEmpty())supplyRuns[id]=list.sortedBy{it.start}.toMutableList()
                }
            }
            o.optJSONArray("exhausted")?.let{ array->
                for(i in 0 until array.length())exhausted+=array.optString(i)
            }
            o.optJSONObject("external")?.let{ external->
                externalType=external.optString("type").trim().take(40)
                externalColor=external.optString("color").trim().take(6)
            }
        }.onFailure{stocks.clear();reset()}
    }
    private fun reset(){
        confirmedPlan=null
        job="";task="";high=0;portions=emptyList();observedSlot=null;mapping=emptyList();plate=null;start=null
        charged.clear();calibrated.clear();cloudCharged.clear();materialHints.clear();supplyRuns.clear();exhausted.clear()
        token++;dirty=true;ended=false
    }
    private fun persist(){
        if(!dirty)return
        save(json("stocks" to JSONArray(stocks.map{(k,v)->json("key" to k,"total" to v.total,"left" to v.left,
            "estimate" to v.estimated,"baseline" to calibrated[k])}),
            "job" to job,"task" to task,"running" to inProgress,"plate" to plate,"start" to start,
            "percent" to high,"slot" to observedSlot,"map" to JSONArray(mapping),
            "bill" to JSONArray(portions.map{it.encode().put("paid",charged[it.id]?:0)}),
            "cloud_paid" to JSONObject(cloudCharged),"cloud_notes" to JSONObject(cloudNotes),
            "cloud_models" to JSONObject(cloudModels),
            "runs" to JSONObject(supplyRuns.mapValues{(_,list)->
                JSONArray(list.map{json("slot" to it.slot,"start" to it.start)})
            }),
            "exhausted" to JSONArray(exhausted.toList()),
            "external" to json("type" to externalType,"color" to externalColor)).toString())
        dirty=false
    }
    fun set(s:Spool,value:Stock?){
        if(value==null){stocks.remove(s.stockKey);calibrated.remove(s.stockKey)}
        else{
            stocks[s.stockKey]=value
            calibrated[s.stockKey]=if(inProgress || ended)high else 0
        }
        dirty=true;persist()
    }
    @Synchronized fun setExternal(type:String,color:String,value:Stock?){
        externalType=type.trim().take(40)
        externalColor=color.trim().take(6)
        if(value==null){stocks.remove(EXTERNAL_STOCK_KEY);calibrated.remove(EXTERNAL_STOCK_KEY)}
        else{
            stocks[EXTERNAL_STOCK_KEY]=value
            calibrated[EXTERNAL_STOCK_KEY]=if(inProgress)high else 0
        }
        // A newly selected cloud roll starts from its own reported weight. Do not
        // carry a previous task's 100% watermark into the next print.
        cloudCharged.remove(EXTERNAL_STOCK_KEY)
        dirty=true;persist()
    }
    @Synchronized fun setCloudNote(stockKey:String,note:String,model:String=""){
        val nextNote=note.trim()
        val nextModel=model.trim()
        var changed=false
        if(cloudNotes[stockKey].orEmpty()!=nextNote){
            if(nextNote.isBlank())cloudNotes.remove(stockKey) else cloudNotes[stockKey]=nextNote
            changed=true
        }
        if(cloudModels[stockKey].orEmpty()!=nextModel){
            if(nextModel.isBlank())cloudModels.remove(stockKey) else cloudModels[stockKey]=nextModel
            changed=true
        }
        if(!changed)return
        dirty=true;persist()
    }
    // Operator-confirmed empty roll: retire only this stock immediately. If the
    @Synchronized fun remainingFor(stockKey:String):Double? = stocks[stockKey]?.left
    // printer has already moved to an identical backup roll, start its supply
    // segment at the confirmation progress so the final roll is charged alone.
    @Synchronized fun confirmEmpty(stockKey:String,slot:Int,currentSlot:Int?,r:Report){
        exhausted+=stockKey
        stocks[stockKey]?.let{stocks[stockKey]=it.copy(left=0.0,estimated=false)}
        calibrated[stockKey]=high
        cloudCharged[stockKey]=100
        if(inProgress && currentSlot!=null && currentSlot!=slot && r.hasReel(currentSlot)){
            val next=r.slots.firstOrNull{it.number==currentSlot}
            if(next!=null){
                val target=portions.filter{part->
                    supplySlotAt(part,high)==slot && materialHints[part.id]?.let{hint->
                        materialMatchScore(hint.first,hint.second,next.type,next.color)!=null
                    }==true
                }.singleOrNull()
                if(target!=null){
                    val runs=supplyRuns.getOrPut(target.id){mutableListOf(SupplyRun(slot,0))}
                    if(runs.none{it.slot==currentSlot && it.start==high})runs+=SupplyRun(currentSlot,high)
                    supplyRuns[target.id]=runs.sortedBy{it.start}.toMutableList()
                }
            }
        }
        dirty=true;persist()
    }
    private fun slotFor(part:Portion):Int?{
        val mapped=part.slot ?: mapping.getOrNull(part.id-1)
        if(mapped!=null && mapped>=0 && mapped!=255)return mapped
        if(observedSlot==254)return 254
        return if(portions.size==1)observedSlot else null
    }
    fun decorate(r:Report):Report {
        val external=Spool(254,externalType,externalColor,local=stocks[EXTERNAL_STOCK_KEY],
            cloudNote=cloudNotes[EXTERNAL_STOCK_KEY].orEmpty(),cloudModel=cloudModels[EXTERNAL_STOCK_KEY].orEmpty())
        val spools=(r.slots.filter{it.number!=254}+external).sortedBy{it.number}
            .map{s->s.copy(local=stocks[s.stockKey],cloudNote=cloudNotes[s.stockKey].orEmpty(),
                cloudModel=cloudModels[s.stockKey].orEmpty())}
        val note=when{
            !r.printing || spools.none{it.local!=null} -> ""
            portions.isEmpty() -> "等待切片用量 · 尚未扣料"
            portions.any{slotFor(it)==null} -> "料槽映射不完整 · 未知料槽不扣料"
            portions.all{slotFor(it)?.let(::slotUnit)==null} -> "当前任务未使用 AMS"
            else -> "本机按打印进度估算余量"
        }
        return r.copy(slots=spools,usageNote=note)
    }
    fun planned(plan:PrintPlan,usage:List<Portion>,at:Long) {
        localPlan=plan.copy(plate=plan.plate.copy(thumb=null)) to usage
        sent=at
    }
    internal data class UsageMapping(val id:Int,val grams:Double,val material:String,val color:String,val slot:Int?)
    @Synchronized fun usageMappings(r:Report):List<UsageMapping>{
        val live=decorate(r)
        return portions.map{part->
            val hint=materialHints[part.id]
            val spool=slotFor(part)?.let{slot->live.slots.firstOrNull{it.number==slot}}
            UsageMapping(part.id,part.grams,hint?.first ?: spool?.type.orEmpty(),
                hint?.second ?: spool?.color.orEmpty(),slotFor(part))
        }
    }
    // Explicit operator mapping is the final fallback when slice metadata and
    // live tray reports cannot identify a roll. Only unresolved filaments may be
    // assigned; resolved consumption watermarks are never moved between rolls.
    @Synchronized fun mapManually(r:Report,choices:Map<Int,Int>){
        val live=decorate(r)
        val unresolved=portions.filter{slotFor(it)==null}.map{it.id}.toSet()
        require(choices.keys==unresolved){"请为每种未识别耗材选择一个料槽"}
        require(choices.values.distinct().size==choices.size){"同一切片耗材不能重复选择同一个料槽"}
        val occupied=portions.filter{slotFor(it)!=null}.mapNotNull{slotFor(it)}.toSet()
        require(choices.values.none{it in occupied}){"所选料槽已分配给其他耗材"}
        for((id,slot) in choices){
            require(slot==254 || slotUnit(slot)!=null){"无效料槽"}
            require(live.hasReel(slot)){"${slotName(slot)} 当前没有可记账耗材"}
        }
        portions=portions.map{if(it.id in choices)it.copy(slot=choices[it.id]) else it}
        dirty=true
        applyUsage(r)
        persist()
    }
    @Synchronized fun needsUsage()=portions.isEmpty() && inProgress && stocks.isNotEmpty() && job.isNotBlank()
    @Synchronized fun needsMappingRepair()=portions.isNotEmpty() && portions.any{slotFor(it)==null}
    @Synchronized fun runId()=token
    // Studio-originated jobs may omit ams_mapping. Resolve only an unambiguous
    // material + color match; never guess between identical rolls or override
    // a mapping reported by the printer.
    private fun inferMapping(materials:List<Material>,r:Report):Map<Int,Int>{
        if(materials.isEmpty())return emptyMap()
        val result=mutableMapOf<Int,Int>()
        val used=mapping.filter{it>=0 && it!=255}.toMutableSet()
        val pool=r.slots.filter{s->r.present(s.number) || (s.number==254 && r.hasReel(254))}
        for(m in materials.sortedBy{it.index}){
            if(m.index in 1..mapping.size && mapping[m.index-1] in 0..254)continue
            val available=pool.filter{it.number !in used}
            val scored=available.mapNotNull{s->materialMatchScore(m.type,m.color,s.type,s.color)?.let{s to it}}
            val exact=scored.filter{it.second==2}
            val pick=when{
                exact.size==1 -> exact.single().first
                exact.isEmpty() && scored.size==1 -> scored.single().first
                else -> null
            }
            if(pick!=null){result[m.index]=pick.number;used+=pick.number}
        }
        return result
    }
    private fun runsFor(part:Portion):List<SupplyRun>{
        supplyRuns[part.id]?.takeIf{it.isNotEmpty()}?.let{return it}
        val slot=slotFor(part) ?: return emptyList()
        return listOf(SupplyRun(slot,0))
    }
    private fun supplySlotAt(part:Portion,percent:Int):Int?{
        val runs=runsFor(part)
        if(runs.isEmpty())return null
        return runs.lastOrNull{it.start<=percent}?.slot ?: runs.first().slot
    }
    // AMS backup can move one slice filament to another roll of the same
    // material/colour when the first one empties. Record the boundary so later
    // progress is charged to the roll that actually supplied the filament.
    private fun recordSwitch(r:Report,from:Int,to:Int,at:Int){
        if(from==to)return
        val before=r.slots.firstOrNull{it.number==from} ?: return
        val after=r.slots.firstOrNull{it.number==to} ?: return
        if(materialMatchScore(before.type,before.color,after.type,after.color)==null)return
        val target=portions.filter{part->
            supplySlotAt(part,at)==from &&
                materialHints[part.id]?.let{h->materialMatchScore(h.first,h.second,before.type,before.color)!=null}!=false
        }.singleOrNull() ?: return
        val current=supplyRuns.getOrPut(target.id){mutableListOf(SupplyRun(from,0))}
        if(current.last().slot==to)return
        val start=maxOf(at,charged[target.id]?:0,current.last().start).coerceIn(0,100)
        current+=SupplyRun(to,start)
        supplyRuns[target.id]=current.sortedBy{it.start}.toMutableList()
        dirty=true
    }
    // The printer reports the slot it is feeding right now. When duplicate rolls
    // prevented a unique slice-only match, bind an unresolved filament only if
    // its slice material/colour is the sole unresolved match for that live slot.
    private fun resolveObserved(r:Report){
        val slot=observedSlot ?: return
        val live=r.slots.firstOrNull{it.number==slot} ?: return
        if(live.type.isBlank())return
        val candidates=portions.filter{part->
            val direct=part.slot ?: mapping.getOrNull(part.id-1)?.takeIf{it in 0..254}
            direct==null && materialHints[part.id]?.let{hint->
                materialMatchScore(hint.first,hint.second,live.type,live.color)!=null
            }==true
        }
        if(candidates.size!=1)return
        val id=candidates.single().id
        portions=portions.map{if(it.id==id && it.slot==null)it.copy(slot=slot) else it}
        dirty=true
    }
    fun attach(id:Long,bill:List<Portion>,r:Report,materials:List<Material> = emptyList()){
        if(token!=id || (!inProgress && !ended) || portions.isEmpty() && bill.isEmpty())return
        if(portions.isNotEmpty() && !needsMappingRepair())return
        if(materials.isNotEmpty())for(m in materials)materialHints[m.index]=m.type to m.color
        val inferred=inferMapping(materials,r)
        // A task may already have usage from an older app version or before its
        // slice was available. Repair unresolved entries without replacing the
        // existing usage curve or charging anything twice.
        portions=if(portions.isNotEmpty())portions.map{
            if(it.slot==null && inferred.containsKey(it.id))it.copy(slot=inferred[it.id]) else it
        }else bill.map{
            if(it.slot==null && inferred.containsKey(it.id))it.copy(slot=inferred[it.id]) else it
        }
        dirty=true
        applyUsage(r)
        persist()
    }
    private fun applyUsage(r:Report){
        if(high==0)return
        val live=decorate(r)
        for(part in portions){
            val runs=runsFor(part)
            if(runs.isEmpty())continue
            val last=charged[part.id]?:0
            var applied=false
            for(i in runs.indices){
                val run=runs[i]
                val end=if(i+1<runs.size)runs[i+1].start else 100
                val slot=run.slot
                if(!live.hasReel(slot))continue
                val s=live.slots.firstOrNull{it.number==slot} ?: continue
                applied=true
                val key=s.stockKey
                if(key in exhausted)continue
                val from=maxOf(last,run.start,calibrated[key]?:0)
                val to=minOf(high,end)
                if(to<=from)continue
                val stock=stocks[key]
                if(stock!=null){
                    val used=(part.used(to)-part.used(from)).coerceAtLeast(0.0)
                    if(used>0)stocks[key]=stock.copy(left=(stock.left-used).coerceAtLeast(0.0),estimated=true)
                }
                dirty=true
            }
            if(applied)charged[part.id]=high
        }
    }
    internal data class CloudUse(val stockKey:String,val slot:Int,val grams:Double)
    @Synchronized fun pendingCloudUsage(r:Report):List<CloudUse>{
        if(portions.isEmpty())return emptyList()
        val live=decorate(r)
        val totals=mutableMapOf<String,Pair<Int,Double>>()
        for(part in portions){
            val runs=runsFor(part)
            if(runs.isEmpty())continue
            val to=charged[part.id]?:0
            if(to<=0)continue
            for(i in runs.indices){
                val run=runs[i]
                val end=if(i+1<runs.size)runs[i+1].start else 100
                val spool=live.slots.firstOrNull{it.number==run.slot} ?: continue
                if(!live.hasReel(run.slot))continue
                val key=spool.stockKey
                if(key in exhausted)continue
                val from=maxOf(run.start,cloudCharged[key]?:0,calibrated[key]?:0)
                val until=minOf(to,end)
                if(until<=from)continue
                val used=(part.used(until)-part.used(from)).coerceAtLeast(0.0)
                if(used<=0)continue
                val old=totals[key]
                totals[key]=(run.slot to (old?.second?:0.0)+used)
            }
        }
        return totals.map{(key,value)->CloudUse(key,value.first,value.second)}
    }
    private fun syncedProgress(use:CloudUse):Int{
        var best=0
        for(part in portions){
            val to=charged[part.id]?:0
            val runs=runsFor(part)
            for(i in runs.indices){
                if(runs[i].slot!=use.slot)continue
                val end=if(i+1<runs.size)runs[i+1].start else 100
                best=maxOf(best,minOf(to,end))
            }
        }
        return if(best>0)best else charged.values.maxOrNull()?:0
    }
    @Synchronized fun markCloudSynced(uses:List<CloudUse>){
        var changed=false
        for(use in uses){
            val key=use.stockKey
            val current=cloudCharged[key]?:0
            val live=syncedProgress(use)
            if(live>current){cloudCharged[key]=live;changed=true}
        }
        if(changed)dirty=true
        persist()
    }
    fun observe(report:Report,at:Long){
        val r=decorate(report)
        // An explicitly removed untagged spool has no stable identity to carry over.
        if(stocks.isNotEmpty()) for(s in r.slots){
            val prefix="slot-${s.number}-"
            val stale={key:String->key.startsWith(prefix) && (!r.hasReel(s.number) || key!=s.stockKey)}
            val stockChanged=stocks.keys.removeAll(stale)
            val noteChanged=cloudNotes.keys.removeAll(stale)
            val modelChanged=cloudModels.keys.removeAll(stale)
            if(stockChanged || noteChanged || modelChanged)dirty=true
        }
        if(localPlan!=null && at-sent>120000)localPlan=null
        val active=r.printing
        val finish=r.state=="FINISH"
        if(!active && inProgress && r.taskId.isNotBlank() && r.taskId!="0" &&
            task.isNotEmpty() && fingerprint(r.taskId)!=task){
            reset()
            inProgress=false
        }
        var switchedFrom:Int?=null
        if(active){
            val title=r.name.ifBlank{r.gcodeFile}
            if(title!=lastName){
                lastName=title
                lastNameHash=if(title.isBlank())"" else fingerprint(title)
            }
            val name=lastNameHash
            val id=r.taskId.takeUnless{it=="0" || it.isBlank()}?.let(::fingerprint).orEmpty()
            val different=id.isNotEmpty() && task.isNotEmpty() && id!=task
            val restarted=r.state=="PREPARE" && previous in listOf("RUNNING","PAUSE") && high>0 && r.progress==0
            val changed=previous.isEmpty() && job.isNotEmpty() && name.isNotEmpty() && job!=name
            val freshTime=r.timing.start?.let{time->start?.let{time>it+60_000}}==true
            if(!inProgress || different || restarted || changed || freshTime)reset()
            if(start==null && r.timing.start!=null){start=r.timing.start;dirty=true}
            inProgress=true
            if(name.isNotBlank() && job!=name){job=name;dirty=true}
            if(id.isNotBlank() && task!=id){task=id;dirty=true}
            if(r.mapping.isNotEmpty() && mapping!=r.mapping){mapping=r.mapping;dirty=true}
            if(plate==null && r.modelKey().plate!=null){plate=r.modelKey().plate;dirty=true}
            val pending=localPlan
            if(pending!=null && at-sent in 0..120000 && r.modelKey().matches(pending.first.item) &&
                (plate==null || pending.first.plate.number==plate || pending.first.item.raw)){
                val plan=pending.first
                if(!plan.item.raw){
                    mapping=List(plan.plate.slots){i->plan.mapping[i+1]?.number?.takeIf{plan.ams}?:-1}
                    if(!plan.ams && mapping.isEmpty())mapping=listOf(-1)
                }
                confirmedPlan=plan
                portions=pending.second
                localPlan=null
                dirty=true
            }
            if(r.state=="RUNNING" && r.tray!=null && r.hasReel(r.tray) && observedSlot!=r.tray){
                switchedFrom=observedSlot
                observedSlot=r.tray;dirty=true
            }
            if(r.state=="RUNNING" && observedSlot!=null)resolveObserved(r)
        }
        if(inProgress && (active || finish || r.state in listOf("FAILED","IDLE","CANCELLED","CANCELED"))){
            val progress=when{
                finish -> 100
                r.state=="PREPARE" -> 0
                r.progress!=null -> r.progress
                (r.layers?:0)>0 && r.layer!=null -> ((r.layer-1).coerceAtLeast(0)*100L/r.layers!!).toInt()
                else -> high
            }.coerceIn(0,100)
            if(progress>high){high=progress;dirty=true}
            val from=switchedFrom
            if(active && r.state=="RUNNING" && from!=null && observedSlot!=null)
                recordSwitch(r,from,observedSlot!!,high)
            applyUsage(r)
            if(!active){inProgress=false;ended=true;dirty=true}
        }
        if(ended && !active && r.state.isNotBlank())applyUsage(r)
        if(r.state.isNotBlank())previous=r.state
        persist()
    }
}
