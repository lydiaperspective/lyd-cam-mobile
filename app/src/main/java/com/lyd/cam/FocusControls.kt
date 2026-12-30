package com.lyd.cam

import kotlin.math.roundToInt

data class FocusCapabilities(
    val auto: Boolean = false,
    val manual: Boolean = false,
    val tap: Boolean = false,
    val maximum: Float = 0f,
    val units: String = "D",
    val initialFraction: Float = 0f
) {
    fun display(value:Float):String = if(units=="%") "${(value*100).roundToInt()}%"
    else if(value<0.005f) "∞" else "${"%.2f".format(value*maximum)} D"
}
enum class FocusFeedback { SEARCHING, FOCUSED, FAILED, IDLE }

/** Map a point in the unrotated/unmirrored preview buffer into the sensor's
 * center-cropped active region. The view transform is inverted before this. */
object FocusMath {
    fun sensorPoint(x:Float,y:Float,left:Int,top:Int,width:Int,height:Int,previewWidth:Int,previewHeight:Int): Pair<Int,Int> {
        require(width>0&&height>0&&previewWidth>0&&previewHeight>0)
        val sensorAspect=width.toFloat()/height
        val previewAspect=previewWidth.toFloat()/previewHeight
        val visibleWidth=if(sensorAspect>previewAspect)height*previewAspect else width.toFloat()
        val visibleHeight=if(sensorAspect<previewAspect)width/previewAspect else height.toFloat()
        val sx=(left+(width-visibleWidth)/2+x.coerceIn(0f,1f)*visibleWidth).roundToInt().coerceIn(left,left+width-1)
        val sy=(top+(height-visibleHeight)/2+y.coerceIn(0f,1f)*visibleHeight).roundToInt().coerceIn(top,top+height-1)
        return sx to sy
    }
}

enum class FlashMode(val label:String) { OFF("Off"), AUTO("Automatic"), ON("Always on") }
data class FlashCapabilities(val available:Boolean=false,val automatic:Boolean=false)
object FlashMath {
    /** Approximate low-light video decision using the camera's AE exposure/ISO;
     * torch is held for the clip to avoid oscillating as it changes exposure. */
    fun lowLight(exposureNs:Long?,iso:Int?,flashRequired:Boolean):Boolean =
        flashRequired || (exposureNs!=null&&iso!=null&&exposureNs>0&&iso>0&&exposureNs.toDouble()*iso/1_000_000.0>=16_000.0)
}
