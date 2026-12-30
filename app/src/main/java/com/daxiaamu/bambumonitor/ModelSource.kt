package com.daxiaamu.bambumonitor

import java.io.File
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

private val plateName=Regex("""(?:^|/)plate_([1-9]\d{0,2})\.gcode$""",RegexOption.IGNORE_CASE)
private fun stem(value:String)=value.substringAfterLast('/').trim().lowercase().removeSuffix(".3mf").removeSuffix(".gcode")

internal data class ModelKey(val name:String,val file:String,val index:Int?,val task:String,val start:Long?){
    val path=file.removePrefix("ftp://").removePrefix("file://").removePrefix("/sdcard/").trimStart('/')
    val plate=index ?: plateName.find(path)?.groupValues?.get(1)?.toIntOrNull()
    val directory=("/"+path.substringBeforeLast('/',"")).takeIf{
        it!="/" && Listing.safe(it) && !it.endsWith("/Metadata",true) && it!="/tmp"
    }
    fun matches(item:CardItem):Boolean {
        val base=stem(item.name)
        return base.isNotEmpty() && (base==stem(name) || (plateName.find(path)==null && base==stem(path)))
    }
    fun locate(items:List<CardItem>):CardItem?{
        val candidates=items.filter{it.printable && Listing.safe(it.path)}
        if(plateName.find(path)==null){
            if(path.contains('/'))candidates.singleOrNull{it.path.equals("/$path",true)}?.let{return it}
            val exact=candidates.filter{it.name.equals(path.substringAfterLast('/'),true)}
            if(exact.isNotEmpty())return exact.singleOrNull()
        }
        return candidates.filter(::matches).singleOrNull()
    }
    fun select(plates:List<Plate>):Plate?{
        if(plate==null || plates.singleOrNull()?.number==0)return plates.singleOrNull()
        return plates.singleOrNull{it.number==plate}
    }
}
internal fun Report.modelKey()=ModelKey(name,gcodeFile,plateIndex,taskId,timing.start)

internal data class ModelPreview(val plate:Plate?=null,val print:PrintModel?=null,val note:String=""){
    var issue by mutableStateOf<String?>(null)
    val interactive get()=print!=null && issue==null
    val available get()=interactive || plate?.thumb!=null
    val status get()=if(issue==null)note else if(plate?.thumb!=null)"切片预览" else issue.orEmpty()
    val palette:IntArray get(){
        val tones=IntArray(64){0x53d9c2}
        val materials=plate?.materials.orEmpty()
        for(m in materials){
            val rgb=m.color.take(6).toIntOrNull(16)?:continue
            val color=if((rgb and 255)<40 && ((rgb ushr 8) and 255)<40 && rgb ushr 16<40)0x636e7c else rgb
            if(materials.size==1)tones.fill(color)
            if(m.index in 1..64)tones[m.index-1]=color
        }
        return tones
    }
}
internal suspend fun platePreview(file:File?,plate:Plate,example:Int?=null,cache:PreviewCache?=null,
    cacheKey:String?=null,usage:UsageScan?=null):ModelPreview{
    val key=cacheKey ?: file?.let{"${it.absolutePath}|${it.length()}|${it.lastModified()}|${plate.number}|${plate.md5}"}
    if(file!=null && cache!=null && key!=null){
        cache.memory(key)?.let{return it}
        val disk=cache.disk(key)
        if(disk!=null)return ModelPreview(plate,disk).also{cache.remember(key,it)}
    }
    val print=try{
        when{
            example!=null -> withContext(Dispatchers.Default){DemoModels.sample(example)}
            file!=null -> readModel(file,plate,usage)
            else -> null
        }
    }catch(e:CancellationException){throw e}catch(_:OutOfMemoryError){null}catch(_:Exception){null}
    if(file!=null && print!=null && cache!=null && key!=null){
        cache.remember(key,ModelPreview(plate,print))
        withContext(Dispatchers.IO){cache.rememberDisk(key,print)}
    }
    return ModelPreview(plate,print,if(print!=null)"" else if(plate.thumb!=null)"切片预览" else "暂无模型预览")
}

internal data class SentModel(val item:CardItem,val model:ModelPreview,val at:Long){
    fun matches(key:ModelKey,time:Long)=time-at in 0..120000 && key.matches(item) &&
        (key.plate==null || key.plate==model.plate?.number || item.raw)
}

// Never choose the newest file by date. It can be an unrelated upload.
internal suspend fun PanelApp.activePreview(key:ModelKey,report:(ModelPreview)->Unit):ModelPreview {
    val memoryKey="${config.value.printer.serial}|${key.path}|${key.name}|${key.plate}|${key.task}|${key.start}"
    previewCache.memory(memoryKey)?.let{return it}
    return bambu.sourceLock.withLock {
        val card=bambu.card()
        val book=bambu.stock
        val id=book?.runId()
        withPlate(card,key){tmp,plate->
            report(ModelPreview(plate,note="生成 3D…"))
            val diskKey="${config.value.printer.serial}|${key.path}|${key.name}|${key.plate}|${plate.md5}"
            val cached=previewCache.memory(diskKey)?.print ?: previewCache.disk(diskKey)
            val needsUsage=book!=null && id!=null && (book.needsUsage() || book.needsMappingRepair())
            val scan=if(needsUsage)UsageScan() else null
            val result=if(cached!=null){
                if(scan!=null)bambu.attachUsage(book!!,id!!,key,measureUsage(tmp,plate),plate.materials)
                ModelPreview(plate,cached)
            }else platePreview(tmp,plate,cache=previewCache,cacheKey=diskKey,usage=scan)
            if(scan!=null && cached==null)bambu.attachUsage(book!!,id!!,key,scan.portions(plate),plate.materials)
            previewCache.remember(memoryKey,result)
            result
        }
    }
}

internal suspend fun PanelApp.withPlate(card:SdCard,key:ModelKey,read:suspend (File,Plate)->ModelPreview):ModelPreview{
    val item=key.locate(card.taskFiles(key))?:return ModelPreview(note="未匹配到文件")
    val sliceKey="${config.value.printer.serial}|${item.path}|${item.size}|${item.stamp}"
    previewCache.slice(sliceKey)?.let{cached->
        val plates=try{Slices.read(cached)}catch(_:Exception){cached.delete();null}
        if(plates!=null){
            val plate=key.select(plates)?:return ModelPreview(note="盘号不明确")
            return read(cached,plate)
        }
    }
    val tmp=File.createTempFile("slice-",".tmp",cacheDir)
    try{
        val plates=card.download(item,tmp){}
        val plate=key.select(plates)?:return ModelPreview(note="盘号不明确")
        withContext(Dispatchers.IO){previewCache.rememberSlice(sliceKey,tmp,item.size)}
        return read(tmp,plate)
    }finally{tmp.delete()}
}

internal suspend fun SdCard.taskFiles(key:ModelKey):List<CardItem>{
    val root=list("/")
    val dirs=listOfNotNull(key.directory,root.firstOrNull{it.folder && it.name.equals("cache",true)}?.path).distinct()
    val all=root.toMutableList()
    for(dir in dirs)all+=list(dir)
    return all
}
