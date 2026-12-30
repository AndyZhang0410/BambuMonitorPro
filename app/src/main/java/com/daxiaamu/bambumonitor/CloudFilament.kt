package com.daxiaamu.bambumonitor

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

// Some cloud responses use JSON null while older endpoints return the text "null".
// Neither is a usable filament name, note or device label.
internal fun cloudText(value:String?):String=value?.trim()?.takeUnless{it.isEmpty() || it.equals("null",true)}.orEmpty()

internal data class CloudSpool(
    val id:Long,val name:String,val type:String,val color:String,val netWeight:Int?,
    val total:Int?,val device:String,val deviceId:String="",val amsId:Int?,val slotId:Int?,
    val note:String=""
){
    companion object {
        fun read(o:JSONObject):CloudSpool?{
            val id=o.optLong("id")
            if(id<=0)return null
            return CloudSpool(id,cloudText(o.optString("filamentName")).ifBlank{cloudText(o.optString("displayName"))},
                cloudText(o.optString("filamentType")),cloudText(o.optString("color")),
                if(o.has("netWeight") && !o.isNull("netWeight"))o.optInt("netWeight") else null,
                if(o.has("totalNetWeight") && !o.isNull("totalNetWeight"))o.optInt("totalNetWeight") else null,
                cloudText(o.optString("deviceName")).ifBlank{cloudText(o.optString("devId"))},
                cloudText(o.optString("devId")),
                if(o.has("amsId") && !o.isNull("amsId"))o.optInt("amsId") else null,
                if(o.has("slotId") && !o.isNull("slotId"))o.optInt("slotId") else null,
                cloudText(o.optString("note")).ifBlank{cloudText(o.optString("remark"))})
        }
    }
    // filamentName is the full product model (PLA Basic, PETG Matte, ...).
    // displayName can be only a color/custom name, so it is a fallback.
    val materialName:String get()=cloudText(name).ifBlank{cloudText(type)}
    val displayLabel:String get(){
        val material=materialName.ifBlank{"耗材 #$id"}
        val remark=cloudText(note)
        return if(remark.isBlank())"$material · 拓竹官方耗材" else "$material · $remark"
    }
    val label get()=displayLabel+
        (netWeight?.let{" · ${it}g"}?:"")+
        (if(device.isNotBlank())" · $device" else "")+
        (amsId?.let{if(it==254)" · 外置" else " · AMS $it"}?:"")+
        (slotId?.let{if(amsId==254)"" else " · 槽 ${it+1}"}?:"")
}

internal enum class CloudMatch { MANUAL, SLOT }
internal data class ResolvedCloudUse(val use:PendingCloudUse,val cloudId:Long,val source:CloudMatch)
internal data class ResolvedCloudSpool(val spool:Spool,val cloud:CloudSpool,val source:CloudMatch)

internal object CloudSpoolMatcher {
    private fun serial(value:String)=value.trim().uppercase()
    fun match(printer:Printer,slot:Int,spools:List<CloudSpool>):CloudSpool?{
        val serial=serial(printer.serial)
        if(serial.isBlank())return null
        val unit=slotUnit(slot)?:return null
        val index=slotIndex(slot)
        val matches=spools.filter{
            serial(it.deviceId)==serial && it.amsId==unit && it.slotId==index
        }
        // An ambiguous cloud binding is not safe to charge automatically.
        return matches.singleOrNull()
    }
    fun resolve(printer:Printer,pending:List<PendingCloudUse>,bindings:Map<String,Long>,
                spools:List<CloudSpool>):List<ResolvedCloudUse>{
        val resolved=pending.map{use->
            val key=printer.serial.uppercase()+"|"+use.stockKey
            val manual=bindings[key]
            if(manual!=null)ResolvedCloudUse(use,manual,CloudMatch.MANUAL)
            else ResolvedCloudUse(use,match(printer,use.slot,spools)?.id
                ?:throw DeviceError("${slotName(use.slot)} 未手动绑定，且云端没有唯一匹配的打印机/AMS/槽位，请先选择云端耗材"),
                CloudMatch.SLOT)
        }
        if(resolved.map{it.cloudId}.distinct().size!=resolved.size)
            throw DeviceError("多个本地料卷对应到同一云端耗材，请先修正绑定，避免覆盖余量")
        return resolved
    }
    fun unoccupied(printer:Printer,spools:List<Spool>,bindings:Map<String,Long>,
                   cloud:List<CloudSpool>):List<CloudSpool>{
        val externalKey=printer.serial.uppercase()+"|"+EXTERNAL_STOCK_KEY
        val occupied=bindings.filterKeys{it!=externalKey}.values.toMutableSet()
        spools.filter{it.number!=254 && it.number.hasTrayAddress()}.forEach{spool->
            val key=printer.serial.uppercase()+"|"+spool.stockKey
            val manual=bindings[key]
            if(manual!=null)occupied+=manual else match(printer,spool.number,cloud)?.let{occupied+=it.id}
        }
        return cloud.filter{spool->
            spool.id !in occupied && (spool.slotId==null || spool.amsId==null || spool.amsId==254)
        }
    }
    fun resolveLocal(printer:Printer,spools:List<Spool>,bindings:Map<String,Long>,
                     cloud:List<CloudSpool>):List<ResolvedCloudSpool>{
        val byId=cloud.associateBy{it.id}
        val resolved=spools.map{spool->
            val key=printer.serial.uppercase()+"|"+spool.stockKey
            val manual=bindings[key]
            val automatic=if(manual==null)match(printer,spool.number,cloud) else null
            val selected=manual?.let{byId[it]} ?: automatic
                ?:throw DeviceError("${spool.displayLabel} 未手动绑定，且云端没有唯一匹配的打印机/AMS/槽位，请先选择云端耗材")
            ResolvedCloudSpool(spool,selected,if(manual!=null)CloudMatch.MANUAL else CloudMatch.SLOT)
        }
        if(resolved.map{it.cloud.id}.distinct().size!=resolved.size)
            throw DeviceError("多个本地料卷对应到同一云端耗材，请先修正绑定，避免覆盖本地余量")
        return resolved
    }
}

internal sealed class CloudLogin {
    data class Success(val token:String):CloudLogin()
    data class NeedCode(val message:String):CloudLogin()
    data class NeedTfa(val message:String):CloudLogin()
}

internal data class CloudState(
    val busy:Boolean=false,val message:String="",val spools:List<CloudSpool> = emptyList(),
    val pending:Int=0,val lastTask:String="",val emptyPrompts:Map<Int,EmptySpoolPrompt> = emptyMap()
)

internal data class EmptySpoolPrompt(val printerSerial:String,val stockKey:String,val slot:Int,
                                      val type:String,val color:String,val uid:String)

internal data class PendingCloudUse(val taskId:String,val stockKey:String,val slot:Int,val grams:Double)

internal object EmptySpoolDetector {
    fun removed(previous:Report,next:Report):List<Spool> = previous.slots.filter{old->
        slotUnit(old.number)!=null && old.type.isNotBlank() && previous.hasReel(old.number) &&
            next.slots.any{it.number==old.number} && !next.hasReel(old.number)
    }
}

internal fun cloudLocalStock(spool:Spool,cloud:CloudSpool):Stock{
    val left=cloud.netWeight?.coerceIn(0,10000)
        ?:throw DeviceError("${cloud.displayLabel} 没有有效云端余量，请先核对")
    val total=maxOf(cloud.total?:0,spool.local?.total?:0,spool.capacity?:0,left,1).coerceIn(1,10000)
    return Stock(total,left.toDouble())
}

internal class CloudStore(context:Context){
    private val prefs=context.getSharedPreferences("cloud_filament_v1",0)
    private val uses=mutableListOf<PendingCloudUse>()
    private val tasks=mutableMapOf<String,String>()
    init{ load() }
    @Synchronized fun snapshot():List<PendingCloudUse> = uses.toList()
    @Synchronized fun pendingCount()=uses.size
    @Synchronized fun capture(taskId:String,items:List<FilamentBook.CloudUse>){
        if(taskId.isBlank() || taskId=="0")return
        var changed=false
        for(item in items){
            if(item.grams<=0)continue
            val index=uses.indexOfFirst{it.taskId==taskId && it.stockKey==item.stockKey}
            if(index>=0)uses[index]=uses[index].copy(grams=maxOf(uses[index].grams,item.grams))
            else uses+=PendingCloudUse(taskId,item.stockKey,item.slot,item.grams)
            changed=true
        }
        if(changed)save()
    }
    @Synchronized fun forTask(taskId:String)=uses.filter{it.taskId==taskId}
    @Synchronized fun remove(use:PendingCloudUse){
        val index=uses.indexOfFirst{it.taskId==use.taskId && it.stockKey==use.stockKey}
        if(index>=0){uses.removeAt(index);save()}
    }
    @Synchronized fun removeStock(stockKey:String){
        val before=uses.size
        uses.removeAll{it.stockKey==stockKey}
        if(uses.size!=before)save()
    }
    @Synchronized fun markTask(taskId:String,message:String){tasks[taskId]=message;save()}
    @Synchronized fun taskDone(taskId:String)=tasks[taskId]?.startsWith("已同步")==true
    @Synchronized fun taskMessage(taskId:String)=tasks[taskId].orEmpty()
    private fun save(){
        val array=JSONArray()
        uses.forEach{ array.put(json("task" to it.taskId,"key" to it.stockKey,"slot" to it.slot,"grams" to it.grams)) }
        prefs.edit().putString("uses",array.toString()).putString("tasks",JSONObject(tasks).toString()).apply()
    }
    private fun load(){
        runCatching{
            val array=JSONArray(prefs.getString("uses","[]"))
            for(i in 0 until array.length()){
                val o=array.optJSONObject(i)?:continue
                uses+=PendingCloudUse(o.optString("task"),o.optString("key"),o.optInt("slot"),o.optDouble("grams"))
            }
            val saved=JSONObject(prefs.getString("tasks","{}") ?: "{}")
            saved.keys().asSequence().forEach{tasks[it]=saved.optString(it)}
        }
    }
}

internal class BambuCloudApi(private val client:OkHttpClient=OkHttpClient.Builder()
    .connectTimeout(15,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS).writeTimeout(25,TimeUnit.SECONDS).build()){
    private val media="application/json; charset=utf-8".toMediaType()
    private fun host(region:String)=if(region=="global")"api.bambulab.com" else "api.bambulab.cn"
    private fun execute(request:Request):Pair<Int,JSONObject>{
        client.newCall(request).execute().use{ response->
            val text=response.body?.string().orEmpty()
            val body=if(text.isBlank())JSONObject() else runCatching{JSONObject(text)}.getOrElse{JSONObject().put("raw",text)}
            return response.code to body
        }
    }
    suspend fun login(region:String,email:String,password:String,code:String=""):CloudLogin=withContext(Dispatchers.IO){
        val payload=if(code.isNotBlank())json("account" to email.trim(),"code" to code.trim())
            else json("account" to email.trim(),"password" to password,"apiError" to "")
        val request=Request.Builder().url("https://${host(region)}/v1/user-service/user/login")
            .post(payload.toString().toRequestBody(media)).build()
        val (status,body)=execute(request)
        if(status==401)throw DeviceError("拓竹登录已过期，请重新登录")
        if(status !in 200..299)throw DeviceError("拓竹登录失败（$status），请检查账号、地区或验证码")
        val token=body.optString("accessToken")
        if(token.isNotBlank())CloudLogin.Success(token)
        else when(body.optString("loginType")){
            "verifyCode"->CloudLogin.NeedCode(body.optString("message").ifBlank{"请输入邮箱或短信验证码"})
            "tfa"->CloudLogin.NeedTfa("第一版暂不支持双重验证，请使用验证码登录或关闭双重验证后重试")
            else->throw DeviceError("拓竹返回了未知登录状态")
        }
    }
    suspend fun spools(region:String,token:String):List<CloudSpool> = withContext(Dispatchers.IO){
        val result=mutableListOf<CloudSpool>()
        var offset=0
        for(page in 0 until 50){
            val request=Request.Builder().url("https://${host(region)}/v1/design-user-service/my/filament/v2?offset=$offset&limit=100")
                .header("Authorization","Bearer $token").get().build()
            val (status,body)=execute(request)
            if(status==401)throw DeviceError("拓竹登录已过期，请重新登录")
            if(status !in 200..299)throw DeviceError("读取云端耗材失败（$status）")
            val hits=body.optJSONArray("hits")?:JSONArray()
            for(i in 0 until hits.length()){
                CloudSpool.read(hits.optJSONObject(i) ?: continue)?.let{result+=it}
            }
            if(hits.length()==0)break
            offset+=hits.length()
            val total=body.optInt("total",offset)
            if(offset>=total)break
        }
        result
    }
    suspend fun setWeight(region:String,token:String,id:Long,expected:Int,next:Int):CloudSpool=withContext(Dispatchers.IO){
        require(next in 0..10000)
        val body=json("id" to id,"netWeight" to next)
        val request=Request.Builder().url("https://${host(region)}/v1/design-user-service/my/filament/v2")
            .header("Authorization","Bearer $token").put(body.toString().toRequestBody(media)).build()
        val (status,_)=execute(request)
        if(status==401)throw DeviceError("拓竹登录已过期，请重新登录")
        if(status !in 200..299)throw DeviceError("云端余量写入失败（$status）")
        val fresh=spools(region,token).firstOrNull{it.id==id}?:throw DeviceError("写入后未找到对应料盘")
        if(fresh.netWeight!=next)throw DeviceError("云端余量未确认，请刷新拓竹 App 核对；不要重复扣料")
        fresh
    }
}

internal class CloudFilamentSync(private val app:PanelApp){
    val state=MutableStateFlow(CloudState())
    private val store=CloudStore(app)
    private val api=BambuCloudApi()
    private val mutex=Mutex()
    @Volatile private var modelRefresh=false
    private fun config()=app.config.value
    private fun refreshCount(){state.update{it.copy(pending=store.pendingCount())}}
    suspend fun login(region:String,email:String,password:String,code:String=""):CloudLogin{
        state.update{it.copy(busy=true,message="正在登录拓竹…")}
        return try{
            val result=api.login(region,email,password,code)
            if(result is CloudLogin.Success){
                app.save(config().copy(cloudRegion=region,cloudEmail=email.trim(),cloudToken=result.token))
                loadSpools()
                state.update{it.copy(message="已登录拓竹云端")}
            } else state.update{it.copy(message=if(result is CloudLogin.NeedTfa)result.message else "需要验证码")}
            result
        }catch(e:CancellationException){throw e}
        catch(e:Exception){state.update{it.copy(message=e.explain())};throw e}
        finally{state.update{it.copy(busy=false)}}
    }
    suspend fun loadSpools(){
        val cfg=config()
        if(cfg.cloudToken.isBlank())return
        state.update{it.copy(busy=true,message="正在读取云端耗材…")}
        try{
            val spools=api.spools(cfg.cloudRegion,cfg.cloudToken)
            state.update{it.copy(spools=spools,message="已读取 ${spools.size} 卷耗材")}
            lastModelFingerprint=0 // new cloud data → re-apply model names
            val link=app.bambu.status.value
            val book=app.bambu.stock
            if(book!=null)applyModelNames(cfg.printer,link.report,book,spools)
        }catch(e:Exception){state.update{it.copy(message=e.explain())}}
        finally{state.update{it.copy(busy=false)}}
    }
    private var lastModelFingerprint:Int=0
    private fun applyModelNames(printer:Printer,report:Report,book:FilamentBook,cloud:List<CloudSpool> = state.value.spools){
        if(cloud.isEmpty())return
        // Fingerprint of slot states + cloud data; skip entirely when nothing changed
        // so per-second MQTT updates do not lock, allocate, or recompose the UI.
        val fp=report.slots.filter{report.hasReel(it.number)}.fold(cloud.size*31+config().cloudBindings.size){acc,s->
            acc*31+s.number+s.uid.hashCode()*7+s.type.hashCode()
        }
        if(fp==lastModelFingerprint)return
        lastModelFingerprint=fp
        var changed=false
        synchronized(book){
            val decorated=book.decorate(report)
            report.slots.filter{report.hasReel(it.number)}.forEach{spool->
                val key=bindingKey(printer,spool.stockKey)
                val matched=config().cloudBindings[key]?.let{id->cloud.firstOrNull{it.id==id}}
                    ?:CloudSpoolMatcher.match(printer,spool.number,cloud)
                if(matched!=null){
                    val current=decorated.slots.firstOrNull{it.number==spool.number}
                    if(current?.cloudModel!=matched.materialName || current.cloudNote!=matched.note){
                        book.setCloudNote(spool.stockKey,matched.note,matched.materialName)
                        changed=true
                    }
                }
            }
        }
        if(changed)app.bambu.status.update{if(app.bambu.stock===book)
            it.copy(report=book.decorate(it.report)) else it}
    }
    fun bindingKey(printer:Printer,stockKey:String)=printer.serial.uppercase()+"|"+stockKey
    fun autoMatch(printer:Printer,spool:Spool,cloud:List<CloudSpool>):CloudSpool?=
        CloudSpoolMatcher.match(printer,spool.number,cloud)
    fun bind(printer:Printer,stockKey:String,cloudId:Long?){
        val key=bindingKey(printer,stockKey)
        val next=config().cloudBindings.toMutableMap()
        if(cloudId==null || cloudId<=0)next.remove(key) else next[key]=cloudId
        app.save(config().copy(cloudBindings=next.toMap()))
        lastModelFingerprint=0 // binding changed → re-apply model names on next status
    }
    fun capture(printer:Printer,report:Report,book:FilamentBook){
        if(!config().cloudEnabled || report.taskId.isBlank())return
        val official=config().amsOfficial
        val uses=book.pendingCloudUsage(report).filter{use->
            val unit=slotUnit(use.slot)
            unit==null || unit !in official
        }
        if(uses.isNotEmpty()){store.capture(report.taskId,uses);refreshCount()}
    }
    fun observe(printer:Printer,previous:Report,next:Report,book:FilamentBook){
        observeEmpty(printer,previous,next)
        val cloud=state.value.spools
        if(cloud.isEmpty()){
            // Full model names live in the Bambu inventory, not MQTT. Fetch them
            // once per launch so the spool page does not fall back to PLA/PETG.
            if(!modelRefresh && config().cloudToken.isNotBlank()){
                modelRefresh=true
                app.scope.launch{try{loadSpools()}catch(_:Exception){}finally{modelRefresh=false}}
            }
            return
        }
        applyModelNames(printer,next,book,cloud)
    }
    fun observeEmpty(printer:Printer,previous:Report,next:Report){
        val cfg=config()
        if(!cfg.cloudEnabled || cfg.cloudToken.isBlank())return
        val removed=EmptySpoolDetector.removed(previous,next)
        if(removed.isEmpty())return
        state.update{state->
            val prompts=state.emptyPrompts.toMutableMap()
            removed.forEach{spool->
                if(!prompts.containsKey(spool.number))prompts[spool.number]=EmptySpoolPrompt(
                    printer.serial.uppercase(),spool.stockKey,spool.number,spool.type,spool.color,spool.uid)
            }
            state.copy(emptyPrompts=prompts)
        }
    }
    fun dismissEmpty(slot:Int){state.update{it.copy(emptyPrompts=it.emptyPrompts-slot)}}
    // 换料：耗材从 AMS 取出但还有余量，立即同步当前余量到云端。
    // 对官方 AMS 和 BMCU 都生效——取出后云端余量即可修改。
    suspend fun confirmSwap(slot:Int){
        val prompt=state.value.emptyPrompts[slot]?:return
        val cfg=config()
        if(cfg.cloudToken.isBlank())throw DeviceError("请先在设置中登录拓竹账号")
        mutex.withLock{
            state.update{it.copy(busy=true,message="正在同步 ${slotName(slot)} 余量到云端…")}
            try{
                val printer=cfg.printer.copy(serial=prompt.printerSerial)
                val cloud=api.spools(cfg.cloudRegion,cfg.cloudToken)
                val key=bindingKey(printer,prompt.stockKey)
                val spool=cfg.cloudBindings[key]?.let{id->cloud.firstOrNull{it.id==id}}
                    ?:CloudSpoolMatcher.match(printer,prompt.slot,cloud)
                    ?:throw DeviceError("未找到对应的云端耗材，请先在设置中手动绑定")
                // 本机记账里这卷还有多少料
                val left=app.bambu.stock?.remainingFor(prompt.stockKey)
                    ?:throw DeviceError("未找到本机余量记录，请先核对")
                val after=left.roundToInt().coerceIn(0,10000)
                val before=spool.netWeight?:throw DeviceError("${spool.name} 没有有效云端余量，请先核对")
                if(before!=after)api.setWeight(cfg.cloudRegion,cfg.cloudToken,spool.id,before,after)
                store.removeStock(prompt.stockKey)
                bind(printer,prompt.stockKey,null)
                refreshCount()
                state.update{it.copy(spools=cloud.map{c->if(c.id==spool.id)c.copy(netWeight=after) else c},
                    emptyPrompts=it.emptyPrompts-slot,
                    message="${slotName(slot)} 已换料：云端余量同步为 ${after} g，其他料卷不受影响")}
            }catch(e:Exception){state.update{it.copy(message=e.explain())};throw e}
            finally{state.update{it.copy(busy=false)}}
        }
    }
    suspend fun confirmEmpty(slot:Int){
        val prompt=state.value.emptyPrompts[slot]?:return
        val cfg=config()
        if(cfg.cloudToken.isBlank())throw DeviceError("请先在设置中登录拓竹账号")
        mutex.withLock{
            state.update{it.copy(busy=true,message="正在将 ${slotName(slot)} 的云端余量更新为 0…")}
            try{
                val printer=cfg.printer.copy(serial=prompt.printerSerial)
                val cloud=api.spools(cfg.cloudRegion,cfg.cloudToken)
                val key=bindingKey(printer,prompt.stockKey)
                val spool=cfg.cloudBindings[key]?.let{id->cloud.firstOrNull{it.id==id}}
                    ?:CloudSpoolMatcher.match(printer,prompt.slot,cloud)
                    ?:throw DeviceError("未找到对应的云端耗材，请先在设置中手动绑定")
                val before=spool.netWeight?:throw DeviceError("${spool.name} 没有有效云端余量，请先核对")
                if(before!=0)api.setWeight(cfg.cloudRegion,cfg.cloudToken,spool.id,before,0)
                val report=app.bambu.status.value.report
                app.bambu.stock?.confirmEmpty(prompt.stockKey,slot,report.tray,report)
                store.removeStock(prompt.stockKey)
                bind(printer,prompt.stockKey,null)
                app.bambu.status.update{if(it.report.connectionId==report.connectionId)
                    it.copy(report=app.bambu.stock?.decorate(it.report) ?: it.report) else it}
                refreshCount()
                state.update{it.copy(spools=cloud.map{if(it.id==spool.id)it.copy(netWeight=0) else it},
                    emptyPrompts=it.emptyPrompts-slot,message="${slotName(slot)} 已按用完处理：云端归零、本机停扣，其他料卷不受影响")}
            }catch(e:Exception){state.update{it.copy(message=e.explain())};throw e}
            finally{state.update{it.copy(busy=false)}}
        }
    }
    suspend fun selectExternal(printer:Printer,spool:Spool,cloudId:Long){
        val cfg=config()
        if(cfg.cloudToken.isBlank())throw DeviceError("请先在设置中登录拓竹账号")
        val link=app.bambu.status.value
        val book=app.bambu.stock ?:throw DeviceError("请先连接打印机")
        if(!link.online)throw DeviceError("请先连接打印机")
        mutex.withLock{
            state.update{it.copy(busy=true,message="正在读取云端耗材…")}
            try{
                val cloud=api.spools(cfg.cloudRegion,cfg.cloudToken)
                val available=CloudSpoolMatcher.unoccupied(printer,link.report.slots,cfg.cloudBindings,cloud)
                val selected=available.firstOrNull{it.id==cloudId}
                    ?:throw DeviceError("该云端耗材已被占用或已不可用，请刷新后重新选择")
                val stock=cloudLocalStock(spool,selected)
                synchronized(book){
                    val current=app.bambu.status.value
                    val live=current.report.slots.find{it.number==254}
                    if(!current.online || app.bambu.stock!==book || live==null)
                        throw DeviceError("打印机连接已变化，请重新选择")
                    book.setCloudNote(EXTERNAL_STOCK_KEY,selected.note,selected.materialName)
                    app.bambu.calibrateExternal(book,live,selected.type.ifBlank{live.type},
                        selected.color.ifBlank{live.color},stock)
                }
                val nextBindings=config().cloudBindings.toMutableMap()
                nextBindings[bindingKey(printer,EXTERNAL_STOCK_KEY)]=selected.id
                app.save(config().copy(cloudBindings=nextBindings.toMap(),cloudEnabled=true))
                state.update{it.copy(spools=cloud,message="外置耗材已选择：${selected.displayLabel}；打印结束后将自动上传用量")}
            }catch(e:Exception){state.update{it.copy(message=e.explain())};throw e}
            finally{state.update{it.copy(busy=false)}}
        }
    }
    suspend fun syncToLocal(){
        val cfg=config()
        if(cfg.cloudToken.isBlank())throw DeviceError("请先在设置中登录拓竹账号")
        val link=app.bambu.status.value
        if(!link.online)throw DeviceError("请先连接打印机")
        val book=app.bambu.stock ?:throw DeviceError("请先连接打印机")
        val local=link.report.slots.filter{link.report.hasReel(it.number)}
        if(local.isEmpty())throw DeviceError("当前没有可同步的已装载耗材")
        mutex.withLock{
            state.update{it.copy(busy=true,message="正在读取云端余量…")}
            try{
                val cloud=api.spools(cfg.cloudRegion,cfg.cloudToken)
                val resolved=CloudSpoolMatcher.resolveLocal(cfg.printer,local,cfg.cloudBindings,cloud)
                val plans=resolved.map{item-> item to cloudLocalStock(item.spool,item.cloud) }
                synchronized(book){
                    val current=app.bambu.status.value
                    if(!current.online || app.bambu.stock!==book)
                        throw DeviceError("打印机连接已变化，请重新同步")
                    val livePlans=plans.map{(item,stock)->
                        val live=current.report.slots.find{it.number==item.spool.number}
                        if(live==null || !current.report.hasReel(live.number) || live.stockKey!=item.spool.stockKey)
                            throw DeviceError("${slotName(item.spool.number)} 料卷已变化，请重新同步")
                        Triple(live,stock,item.cloud)
                    }
                    for((live,stock,cloudSpool) in livePlans){
                        book.setCloudNote(live.stockKey,cloudSpool.note,cloudSpool.materialName)
                        book.set(live,stock)
                    }
                    app.bambu.status.update{if(app.bambu.stock===book)
                        it.copy(report=book.decorate(it.report)) else it}
                }
                state.update{it.copy(spools=cloud,message="已将 ${plans.size} 卷云端耗材同步到本机")}
            }catch(e:Exception){state.update{it.copy(message=e.explain())};throw e}
            finally{state.update{it.copy(busy=false)}}
        }
    }
    suspend fun finished(printer:Printer,report:Report,book:FilamentBook){
        capture(printer,report,book)
        val task=report.taskId
        if(!config().cloudEnabled || task.isBlank() || task=="0")return
        if(store.taskDone(task))return
        mutex.withLock{
            if(store.taskDone(task))return@withLock
            val pending=store.forTask(task)
            if(pending.isEmpty())return@withLock
            state.update{it.copy(busy=true,message="正在同步 ${pending.size} 卷耗材…",lastTask=task)}
            try{
                syncPending(printer,pending)
                store.markTask(task,"已同步 ${pending.size} 卷耗材")
                book.markCloudSynced(pending.map{FilamentBook.CloudUse(it.stockKey,it.slot,it.grams)})
                state.update{it.copy(message="云端余量已同步",pending=store.pendingCount())}
            }catch(e:Exception){
                store.markTask(task,"同步未完成：${e.explain()}")
                state.update{it.copy(message="同步未完成：${e.explain()}",pending=store.pendingCount())}
            }finally{state.update{it.copy(busy=false)}}
        }
    }
    suspend fun retry(){
        val cfg=config()
        if(!cfg.cloudEnabled || cfg.printer.serial.isBlank())return
        mutex.withLock{
            val pending=store.snapshot()
            if(pending.isEmpty()){state.update{it.copy(message="没有待同步记录")};return@withLock}
            state.update{it.copy(busy=true,message="正在重试云端同步…")}
            try{
                syncPending(cfg.printer,pending)
                state.update{it.copy(message="待同步记录已处理",pending=store.pendingCount())}
            }catch(e:Exception){state.update{it.copy(message=e.explain(),pending=store.pendingCount())}}
            finally{state.update{it.copy(busy=false)}}
        }
    }
    private suspend fun syncPending(printer:Printer,pending:List<PendingCloudUse>){
        val cfg=config()
        if(cfg.cloudToken.isBlank())throw DeviceError("请先在设置中登录拓竹账号")
        val cloud=api.spools(cfg.cloudRegion,cfg.cloudToken).associateBy{it.id}
        val resolved=CloudSpoolMatcher.resolve(printer,pending,cfg.cloudBindings,cloud.values.toList())
        for(item in resolved){
            val use=item.use
            val id=item.cloudId
            val spool=cloud[id]?:throw DeviceError("绑定的云端耗材已不存在，请重新绑定")
            val before=spool.netWeight?:throw DeviceError("${spool.name} 没有有效云端余量，请先称重校准")
            val after=(before-use.grams).roundToInt().coerceIn(0,10000)
            if(after==before && use.grams<.5){store.remove(use);continue}
            api.setWeight(cfg.cloudRegion,cfg.cloudToken,id,before,after)
            store.remove(use)
        }
    }
}
