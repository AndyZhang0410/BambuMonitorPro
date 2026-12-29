package com.daxiaamu.bambumonitor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// Each extrusion is a closed prism. One index buffer serves every batch.
// Sorting by top Z lets each draw select a contiguous range for its pass.
internal class PrintGeometry(
    private val data:ShortArray,rawCount:Int,
    private val cx:Int,private val cy:Int,private val cz:Float,
    val sx:Float,val sy:Float,val sz:Float,private val first:Int
) {
    companion object {
        const val BATCH=8192
        const val STRIDE=16
        const val INDICES=36
        private val triangles=intArrayOf(
            0,2,1,0,3,2, 4,5,6,4,6,7,
            0,1,5,0,5,4, 1,2,6,1,6,5,
            2,3,7,2,7,6, 3,0,4,3,4,7)
        fun indices(n:Int):ByteBuffer {
            require(n in 1..BATCH)
            val buf=ByteBuffer.allocateDirect(n*INDICES*2).order(ByteOrder.nativeOrder())
            // Avoid hundreds of thousands of individual direct-buffer calls on cold ART.
            val chunk=ShortArray(minOf(512,n)*INDICES)
            val dst=buf.asShortBuffer()
            for(base in 0 until n step 512){
                var j=0
                for(i in base until minOf(n,base+512))
                    for(t in triangles)chunk[j++]=(i*8+t).toShort()
                dst.put(chunk,0,j)
            }
            return buf
        }
    }

    private fun at(i:Int)=data[i].toInt() and 65535
    var count=rawCount
        private set
    val vertexBytes get()=count*8*STRIDE
    private val low=ShortArray(count){data[it*11+8]}
    private val end=IntArray(65536)
    private val order=IntArray(count)
    private val span=maxOf(sx,sy,sz)
    private val scale=60000f/span
    init {
        repeat(count){end[at(it*11+9)]++}
        for(i in 1..end.lastIndex)end[i]+=end[i-1]
        val cursor=end.copyOf()
        for(i in count-1 downTo 0)order[--cursor[at(i*11+9)]]=i*11
    }
    fun printed(level:Int)=if(level<0)0 else end[(level+first).coerceAtMost(end.lastIndex)]
    // Each block owns a fixed range of the original Z-sorted array. Compact
    // into the front of that range, so changing its length never shifts a neighbour.
    class Block(val start:Int,val limit:Int){
        var count=0
        var done=0
        var boundary=-1
        var dirty=true
        val bytes get()=count*8*STRIDE
    }

    private val previous=IntArray(65536)
    private fun merge(block:Block,cut:Int){
        val start=block.start
        val limit=block.limit
        previous.fill(-1)
        for(j in start until limit){
            val i=order[j]
            low[i/11]=data[i+8]
            var hash=at(i+10)
            for(k in 0..7)hash=hash*31+at(i+k)
            val bucket=(hash xor (hash ushr 16)) and 65535
            val old=previous[bucket]
            previous[bucket]=j
            if(old<0 || old<cut && j>=cut)continue
            val p=order[old]
            if(data[p+9]!=data[i+8] || data[p+10]!=data[i+10])continue
            if((0..7).any{data[p+it]!=data[i+it]})continue
            low[i/11]=low[p/11]
            order[old]=-1
        }
        var write=start
        for(j in start until limit){
            if(j==cut)block.done=write-start
            val i=order[j]
            if(i>=0)order[write++]=i
        }
        block.count=write-start
    }

    // Keep the single-range layout for the non-cached mesh API.
    fun compact(level:Int){
        val block=Block(0,count)
        merge(block,printed(level))
        count=block.count
        end.fill(0)
        for(j in 0 until count)end[at(order[j]+9)]++
        for(i in 1..end.lastIndex)end[i]+=end[i-1]
    }

    inner class Plan(tops:IntArray,level:Int,budget:Int){
        private val sorted=order.copyOf()
        var blocks:List<Block> = buildList{
            var start=0
            // Avoid excessive renderables on tiny layers. Full file previews
            // need no moving cut and keep the single, maximally merged mesh.
            if(printed(level)<count && tops.size>8){
                for(i in 7 until tops.lastIndex step 8){
                    val stop=printed(tops[i])
                    if(stop-start>=BATCH && count-stop>=BATCH){
                        add(Block(start,stop))
                        start=stop
                    }
                }
            }
            add(Block(start,count))
        }
            private set
        var bytes=0
            private set
        var printedCount=0
            private set
        val complete get()=blocks.all{it.done==it.count}
        private val maxBytes=budget

        fun move(level:Int){
            val cut=printed(level)
            for(b in blocks){
                // Fully printed and fully future have identical geometry.
                val boundary=if(cut>b.start && cut<b.limit)cut else -1
                b.dirty=b.count==0 || b.boundary!=boundary
                if(b.dirty){
                    sorted.copyInto(order,b.start,b.start,b.limit)
                    merge(b,cut)
                    b.boundary=boundary
                }
                if(boundary<0)b.done=if(cut>=b.limit)b.count else 0
            }
            bytes=blocks.sumOf{it.bytes}
            if(bytes>maxBytes && blocks.size>1){
                // Allow merging straight walls across the block edges under pressure.
                blocks=listOf(Block(0,count))
                move(level)
                return
            }
            check(bytes<=maxBytes){"Plate exceeds vertex budget"}
            printedCount=blocks.sumOf{it.done}
        }
    }

    fun unitsPerPixel(fitWidth:Int,h:Int,yaw:Float,pitch:Float,zoom:Float):Double {
        val a=abs(cos(yaw));val b=abs(sin(yaw))
        val sw=sx*a+sy*b
        val sh=(sx*b+sy*a)*abs(sin(pitch))+sz*abs(cos(pitch))
        return max(sw/(fitWidth-12),sh/(h-12))*scale/(32767.0*.96*zoom)
    }

    // Bound chord error to 0.11 mm and a fraction of the model span.
    val dragTolerance get()=min(36f,scale*22f)

    fun vertices(start:Int,n:Int,colors:IntArray,native:Boolean=NativePath.available):ByteBuffer {
        require(start>=0 && n in 1..BATCH && start+n<=count)
        val buf=ByteBuffer.allocateDirect(n*8*STRIDE).order(ByteOrder.nativeOrder())
        if(native && NativeMesh.pack(data,order,low,colors,start,n,buf,cx,cy,cz,scale))return buf
        for(index in start until start+n){
            val i=order[index]
            val rgb=colors[at(i+10)]
            for(layer in 8..9){
                val v=if(layer==8)low[i/11].toInt() and 65535 else at(i+9)
                val z=((v-cz)*scale).roundToInt().coerceIn(-32767,32767).toShort()
                for(j in 0..3){
                    val p=i+when(j){0->0;1->2;2->6;else->4}
                    buf.putShort(((at(p)-cx)*scale).roundToInt().coerceIn(-32767,32767).toShort())
                    buf.putShort(((at(p+1)-cy)*scale).roundToInt().coerceIn(-32767,32767).toShort())
                    buf.putShort(z).putShort(32767)
                    buf.put(0).put(0).put(0).put(127) // identity quaternion
                    buf.put((rgb ushr 16).toByte()).put((rgb ushr 8).toByte()).put(rgb.toByte()).put(-1)
                }
            }
        }
        buf.flip()
        return buf
    }
}
