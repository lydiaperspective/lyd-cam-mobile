package com.lyd.cam

import kotlin.math.ceil
import kotlin.math.roundToInt

/** Multipliers relative to the camera's normal field of view. */
data class ZoomRange(val minimum:Float=1f,val maximum:Float=1f){
    init{require(minimum.isFinite()&&maximum.isFinite()&&minimum>0f&&maximum>=minimum)}
    val available get()=maximum>minimum
    val normal get()=1f.coerceIn(minimum,maximum)
    fun clamp(value:Float):Float=if(value.isFinite())value.coerceIn(minimum,maximum)else normal
    fun scale(current:Float,factor:Float):Float=
        if(factor.isFinite()&&factor>0f)(clamp(current).toDouble()*factor).coerceIn(minimum.toDouble(),maximum.toDouble()).toFloat()
        else clamp(current)
}

internal enum class ZoomMethod { NONE,RATIO,CROP }
internal data class ZoomConfiguration(val method:ZoomMethod,val range:ZoomRange=ZoomRange()){
    companion object{
        fun select(ratioSupported:Boolean,ratioMin:Float?,ratioMax:Float?,cropSupported:Boolean,digitalMax:Float?):ZoomConfiguration{
            if(ratioSupported&&ratioMin!=null&&ratioMax!=null&&ratioMin.isFinite()&&ratioMax.isFinite()&&ratioMin>0f&&ratioMax>ratioMin)
                return ZoomConfiguration(ZoomMethod.RATIO,ZoomRange(ratioMin,ratioMax))
            if(cropSupported&&digitalMax!=null&&digitalMax.isFinite()&&digitalMax>1f)
                return ZoomConfiguration(ZoomMethod.CROP,ZoomRange(1f,digitalMax))
            return ZoomConfiguration(ZoomMethod.NONE)
        }
    }
}

internal data class ZoomCrop(val left:Int,val top:Int,val right:Int,val bottom:Int)
internal object ZoomMath{
    /** Centered crop fallback for Camera2 devices without CONTROL_ZOOM_RATIO.
     * Round up so the requested crop never exceeds the reported zoom limit. */
    fun centerCrop(left:Int,top:Int,width:Int,height:Int,ratio:Float):ZoomCrop{
        require(width>0&&height>0)
        val z=if(ratio.isFinite())ratio.coerceAtLeast(1f)else 1f
        val w=ceil(width.toDouble()/z).toInt().coerceIn(1,width)
        val h=ceil(height.toDouble()/z).toInt().coerceIn(1,height)
        val x=left+(width-w)/2;val y=top+(height-h)/2
        return ZoomCrop(x,y,x+w,y+h)
    }
}

/** UVC absolute zoom is reported in focal-length units, not Camera2 ratios.
 * Use the widest positive advertised setting as 1x; do not invent a zoom
 * ratio for zero/negative, fixed, or unadvertised ranges. */
internal data class UsbZoomLimits(val minimum:Int,val maximum:Int){
    init{require(minimum>0&&maximum>minimum)}
    val range=ZoomRange(1f,maximum.toFloat()/minimum)
    fun ratio(raw:Int):Float=range.clamp(raw.toFloat()/minimum)
    fun raw(ratio:Float):Int=(range.clamp(ratio).toDouble()*minimum).roundToInt().coerceIn(minimum,maximum)
    companion object{
        fun from(minimum:Int?,maximum:Int?):UsbZoomLimits?=
            if(minimum!=null&&maximum!=null&&minimum>0&&maximum>minimum)UsbZoomLimits(minimum,maximum)else null
    }
}

/** A pinch or drag must not be mistaken for a single-finger focus tap when
 * the final remaining finger is lifted. */
internal class ViewfinderTouchState(private val slop:Float){
    private var startX=0f
    private var startY=0f
    private var moved=false
    private var multiple=false
    private var active=false
    fun down(x:Float,y:Float){startX=x;startY=y;moved=false;multiple=false;active=true}
    fun multitouch(){multiple=true}
    fun move(x:Float,y:Float){
        val dx=x-startX;val dy=y-startY
        if(dx*dx+dy*dy>slop*slop)moved=true
    }
    fun up(x:Float,y:Float):Boolean{
        move(x,y)
        val tap=active&&!moved&&!multiple
        active=false
        return tap
    }
    fun cancel(){active=false;multiple=true}
}
