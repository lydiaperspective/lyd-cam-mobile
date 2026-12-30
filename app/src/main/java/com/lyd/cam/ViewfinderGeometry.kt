package com.lyd.cam

import kotlin.math.max
import kotlin.math.min

/**
 * Camera2's native window transform already rotates the preview into the device's
 * natural orientation, and mirrors front-facing output. TextureView then stretches
 * that image to its own bounds. Undo the stretch, counter only the display rotation,
 * then scale uniformly. UVC buffers have no Camera2 native-window transform.
 *
 * All angles are clockwise in top-left-origin image coordinates. Capture orientation
 * describes the original (unmirrored) JPEG/MP4, not the extra TextureView rotation.
 */
object ViewfinderOrientation {
    fun normalized(degrees:Int):Int=((degrees%360)+360)%360
    fun captureDegrees(sensor:Int,display:Int,front:Boolean):Int=
        normalized(sensor+if(front)display else -display)

    // Quarter-turns preserve exact axes and avoid floating point trig at 90-degree angles.
    internal fun rotate(x:Float,y:Float,degrees:Int):Pair<Float,Float> = when(normalized(degrees)){
        0->x to y
        90->-y to x
        180->-x to -y
        270->y to -x
        else->error("Camera rotation must be a multiple of 90 degrees")
    }
    internal fun swapped(degrees:Int):Boolean=normalized(degrees)%180==90
}

data class ViewfinderGeometry(
    val viewWidth:Int,val viewHeight:Int,val bufferWidth:Int,val bufferHeight:Int,
    val sensorDegrees:Int,val displayDegrees:Int,val mirrored:Boolean,val fill:Boolean=false
){
    init{
        require(viewWidth>0&&viewHeight>0&&bufferWidth>0&&bufferHeight>0)
        require(sensorDegrees%90==0&&displayDegrees%90==0)
    }
    // Dimensions after the system's automatic sensor rotation (before app rotation).
    val naturalWidth:Float=if(ViewfinderOrientation.swapped(sensorDegrees))bufferHeight.toFloat() else bufferWidth.toFloat()
    val naturalHeight:Float=if(ViewfinderOrientation.swapped(sensorDegrees))bufferWidth.toFloat() else bufferHeight.toFloat()
    val additionalRotation:Int=-displayDegrees
    val orientedWidth:Float=if(ViewfinderOrientation.swapped(displayDegrees))naturalHeight else naturalWidth
    val orientedHeight:Float=if(ViewfinderOrientation.swapped(displayDegrees))naturalWidth else naturalHeight
    val uniformScale:Float=if(fill)max(viewWidth/orientedWidth,viewHeight/orientedHeight)
        else min(viewWidth/orientedWidth,viewHeight/orientedHeight)
    val contentWidth:Float=orientedWidth*uniformScale
    val contentHeight:Float=orientedHeight*uniformScale
    val left:Float=(viewWidth-contentWidth)/2f
    val top:Float=(viewHeight-contentHeight)/2f

    /** Raw, unmirrored buffer coordinates to the displayed frame (for focus/tests). */
    fun bufferToView(nx:Float,ny:Float):Pair<Float,Float>{
        val (rx,ry)=ViewfinderOrientation.rotate((nx-.5f)*bufferWidth,(ny-.5f)*bufferHeight,sensorDegrees)
        val (x,y)=ViewfinderOrientation.rotate(if(mirrored)-rx else rx,ry,additionalRotation)
        return viewWidth/2f+x*uniformScale to viewHeight/2f+y*uniformScale
    }

    /** Invert both our view correction and the native sensor rotation/mirroring.
     * Taps in letterbox bars return null rather than focusing a clamped edge. */
    fun viewToBuffer(x:Float,y:Float):Pair<Float,Float>?{
        if(x<0f||y<0f||x>viewWidth||y>viewHeight||
            x<left||x>left+contentWidth||y<top||y>top+contentHeight)return null
        val (rx,ry)=ViewfinderOrientation.rotate((x-viewWidth/2f)/uniformScale,(y-viewHeight/2f)/uniformScale,displayDegrees)
        val (sx,sy)=ViewfinderOrientation.rotate(if(mirrored)-rx else rx,ry,-sensorDegrees)
        return (sx/bufferWidth+.5f).coerceIn(0f,1f) to (sy/bufferHeight+.5f).coerceIn(0f,1f)
    }
}
