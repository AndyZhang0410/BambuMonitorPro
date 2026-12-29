package com.daxiaamu.bambumonitor

import java.nio.ByteBuffer

internal object NativeMesh {
    external fun pack(data:ShortArray,order:IntArray,low:ShortArray,colors:IntArray,
                      start:Int,count:Int,buffer:ByteBuffer,cx:Int,cy:Int,cz:Float,scale:Float):Boolean

    // Low 32 bits = total index count. High 32 bits = printed range count.
    external fun motion(vertices:ByteBuffer,indices:ByteBuffer,n:Int,split:Int,tolerance:Float):Long
}
