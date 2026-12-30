package com.daxiaamu.bambumonitor

import kotlin.math.*
import java.io.DataInputStream
import java.io.DataOutputStream

// Four corners of the extrusion footprint, lower/upper Z and tool, all in 22 bytes.
// Unsigned fixed point covers [-8, 319] mm at 5 µm, independent of the plate size.
internal class Extrusions private constructor(count:Int) {
    companion object {
        private const val STEP=11
        private fun fixed(mm:Double)=((mm+8)*200).roundToInt()
        fun allocate(count:Int):Extrusions? {
            val rt=Runtime.getRuntime()
            val free=rt.maxMemory()-rt.totalMemory()+rt.freeMemory()
            if(count !in 1..PreviewRuntime.limits.segments)return null
            if(free<count*STEP*2L+PreviewRuntime.limits.heapReserve)return null
            return Extrusions(count)
        }
        fun read(input:DataInputStream):Extrusions{
            require(input.readInt()==STEP){"预览缓存版本不匹配"}
            val count=input.readInt();val size=input.readInt()
            require(count in 1..PreviewRuntime.limits.segments && size==count*STEP)
            val result=Extrusions(count)
            var p=0
            val block=ByteArray(65536)
            while(p<size){
                val n=minOf((size-p)/STEP,block.size/(STEP*2))
                input.readFully(block,0,n*STEP*2)
                val buf=java.nio.ByteBuffer.wrap(block,0,n*STEP*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for(k in 0 until n*STEP)result.data[p+k]=buf.short
                p+=n*STEP
            }
            result.size=size
            result.rebuildBounds()
            return result
        }
    }

    private val data=ShortArray(count*STEP)
    private var size=0
    private var start=0
    private var lastX=Double.NaN
    private var lastY=0.0
    private var firstX=0.0
    private var firstY=0.0
    private var firstDx=0.0
    private var firstDy=0.0
    private var prevDx=0.0
    private var prevDy=0.0
    private var radius=0.0
    private var bottom=Int.MAX_VALUE
    private var top=0
    private var firstTop=Int.MAX_VALUE
    private var left=Double.POSITIVE_INFINITY
    private var right=-left
    private var front=left
    private var back=right
    val levels get()=if(size==0)0 else top-firstTop+1
    val memoryBytes get()=data.size.toLong()*2
    fun relativeZ(z:Int)=z-firstTop

    private fun ends(i:Int,x:Double,y:Double,u:Double,v:Double){
        data[i]=fixed(x+u).toShort(); data[i+1]=fixed(y+v).toShort()
        data[i+2]=fixed(x-u).toShort(); data[i+3]=fixed(y-v).toShort()
    }

    // Share the cross-section of successive moves. Limit the miter on tight
    // reversals and on short segments so the inner edge cannot fold over.
    private fun join(i:Int,j:Int,x:Double,y:Double,ax:Double,ay:Double,bx:Double,by:Double){
        val a=hypot(ax,ay);val b=hypot(bx,by)
        val dot=(ax*bx+ay*by)/(a*b)
        if(dot<-.5 || radius*abs(ax*by-ay*bx)>.49*min(a,b)*a*b*(1+dot))return
        val k=radius/(1+dot)
        val u=-(ay/a+by/b)*k;val v=(ax/a+bx/b)*k
        ends(i,x,y,u,v)
        ends(j,x,y,u,v)
    }

    fun add(x:Double,y:Double,ex:Double,ey:Double,z:Double,width:Double,height:Double,tool:Int):Int {
        val dx=ex-x;val dy=ey-y
        val len=hypot(dx,dy)
        val hi=fixed(z);val lo=fixed(z-height)
        val r=width*.5
        val u=-dy*r/len;val v=dx*r/len
        // Slicers often split one straight wall into tiny moves. Keep one prism
        // when the direction is unchanged and the deviation is below 0.01 mm.
        if(size>=STEP && x==lastX && y==lastY && r==radius && hi.toShort()==data[size-2] &&
            lo.toShort()==data[size-3] && tool.toShort()==data[size-1] &&
            abs(dx*prevDy-dy*prevDx)<=0.01*len && dx*prevDx+dy*prevDy>0){
            val j=size-STEP+4
            ends(j,ex+v,ey-u,u,v)
            left=min(left,min(x,ex)-r);right=max(right,max(x,ex)+r)
            front=min(front,min(y,ey)-r);back=max(back,max(y,ey)+r)
            lastX=ex;lastY=ey;prevDx=dx;prevDy=dy
            if(ex==firstX && ey==firstY){lastX=Double.NaN}
            return hi
        }
        val i=size
        if(i>=data.size)throw DeviceError("切片内容已更改")
        size+=STEP
        ends(i,x-v,y+u,u,v)
        ends(i+4,ex+v,ey-u,u,v)
        data[i+8]=lo.toShort();data[i+9]=hi.toShort();data[i+10]=tool.toShort()
        if(x==lastX && y==lastY && r==radius && data[i-2]==hi.toShort() && data[i-3]==lo.toShort() && data[i-1].toInt()==tool){
            join(i-STEP+4,i,x,y,prevDx,prevDy,dx,dy)
        }else{
            start=i;firstX=x;firstY=y;firstDx=dx;firstDy=dy
        }
        radius=r;lastX=ex;lastY=ey;prevDx=dx;prevDy=dy
        if(ex==firstX && ey==firstY){
            join(i+4,start,ex,ey,dx,dy,firstDx,firstDy)
            lastX=Double.NaN
        }
        left=min(left,min(x,ex)-r);right=max(right,max(x,ex)+r)
        front=min(front,min(y,ey)-r);back=max(back,max(y,ey)+r)
        bottom=min(bottom,lo);top=max(top,hi);firstTop=min(firstTop,hi)
        return hi
    }

    fun write(out:DataOutputStream){
        out.writeInt(STEP);out.writeInt(size/STEP);out.writeInt(size)
        var p=0
        val block=ByteArray(65536)
        while(p<size){
            val n=minOf((size-p)/STEP,block.size/(STEP*2))
            val buf=java.nio.ByteBuffer.wrap(block,0,n*STEP*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for(k in 0 until n*STEP)buf.putShort(data[p+k])
            out.write(block,0,n*STEP*2);p+=n*STEP
        }
    }
    private fun rebuildBounds(){
        left=Double.POSITIVE_INFINITY;right=-left;front=left;back=-front
        bottom=Int.MAX_VALUE;top=0;firstTop=Int.MAX_VALUE
        for(i in 0 until size step STEP){
            for(k in 0..7 step 2){
                val x=(data[i+k].toInt() and 65535)/200.0-8
                val y=(data[i+k+1].toInt() and 65535)/200.0-8
                left=min(left,x);right=max(right,x);front=min(front,y);back=max(back,y)
            }
            val lo=data[i+8].toInt() and 65535;val hi=data[i+9].toInt() and 65535
            bottom=min(bottom,lo);top=max(top,hi);firstTop=min(firstTop,hi)
        }
    }

    fun geometry():PrintGeometry = PrintGeometry(data,size/STEP,
        fixed((right+left)*.5),fixed((back+front)*.5),(top+bottom)*.5f,
        ((right-left)*200).toFloat(),((back-front)*200).toFloat(),(top-bottom).toFloat(),firstTop)
}
