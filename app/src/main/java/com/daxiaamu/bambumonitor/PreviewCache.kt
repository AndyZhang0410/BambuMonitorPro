package com.daxiaamu.bambumonitor

import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

// Memory avoids rebuilding the same scene when changing tabs; disk survives restarts.
internal class PreviewCache(val directory:File,maxBytes:Long){
    private data class Entry(val model:ModelPreview,val bytes:Long,val touched:Long)
    private val memory=LinkedHashMap<String,Entry>(4,.75f,true)
    private val memoryCap=(maxBytes/4).coerceAtMost(384L*1024*1024)
    private val diskCap=maxBytes.coerceAtLeast(64L*1024)
    private val lock=Any()

    init{directory.mkdirs();trimDisk()}

    fun memory(key:String):ModelPreview?=synchronized(lock){memory[key]?.model}
    fun remember(key:String,model:ModelPreview){
        val print=model.print ?: return
        model.issue=null
        val bytes=print.paths.memoryBytes+print.layerTop.size.toLong()*4
        synchronized(lock){
            if(bytes>memoryCap)return
            memory[key]=Entry(model,bytes,System.nanoTime())
            var used=memory.values.sumOf{it.bytes}
            val it=memory.entries.iterator()
            while(used>memoryCap && it.hasNext()){val e=it.next();used-=e.value.bytes;it.remove()}
        }
    }
    fun clearMemory(){synchronized(lock){memory.clear()}}

    fun slice(key:String):File?=synchronized(lock){
        val file=File(directory,"slice-"+hash(key)+".3mf")
        return file.takeIf{it.isFile && it.length()>0}
    }
    fun rememberSlice(key:String,source:File,expected:Long){synchronized(lock){
        if(expected<=0 || source.length()!=expected)return@synchronized
        val file=File(directory,"slice-"+hash(key)+".3mf")
        val tmp=File(file.parentFile,file.name+".tmp")
        try{
            source.copyTo(tmp,overwrite=true)
            if(!tmp.renameTo(file)){tmp.copyTo(file,overwrite=true);tmp.delete()}
            file.setLastModified(System.currentTimeMillis())
            trimDisk()
        }catch(_:Exception){tmp.delete()}
    }}

    fun disk(key:String):PrintModel?=synchronized(lock){
        val file=file(key)
        if(!file.isFile)return null
        return try{
            FileInputStream(file).use{raw->DataInputStream(raw.buffered()).use{
                val model=PrintModel.read(it)
                file.setLastModified(System.currentTimeMillis())
                model
            }}
        }catch(_:Exception){file.delete();null}
    }

    fun rememberDisk(key:String,model:PrintModel)=synchronized(lock){
        val file=file(key)
        val tmp=File(file.parentFile,file.name+".tmp")
        try{
            FileOutputStream(tmp).buffered().use{raw->DataOutputStream(raw).use{PrintModel.write(it,model)}}
            if(!tmp.renameTo(file)){tmp.copyTo(file,overwrite=true);tmp.delete()}
            trimDisk()
        }catch(_:Exception){tmp.delete()}
    }

    private fun hash(key:String)=MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .joinToString(""){"%02x".format(it)}
    private fun file(key:String)=File(directory,"plate-${hash(key)}.geom")
    private fun trimDisk(){
        val files=directory.listFiles{ f->f.isFile && (f.name.endsWith(".geom") || f.name.endsWith(".3mf")) }
            ?.sortedBy{it.lastModified()}.orEmpty()
        var used=files.sumOf{it.length()}
        for(f in files){if(used<=diskCap)break;used-=f.length();f.delete()}
    }
}
