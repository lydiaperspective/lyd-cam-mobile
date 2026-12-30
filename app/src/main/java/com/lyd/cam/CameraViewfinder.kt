package com.lyd.cam

import android.content.Context
import android.graphics.Matrix
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Surface
import android.view.TextureView

/** The system applies Camera2 rotation/mirroring before our TextureView transform.
 * Keep its bounds full-screen, while framing the actual stream without stretching. */
class CameraViewfinder(
    context:Context,private val sensorDegrees:Int,private val mirrored:Boolean,
    private val isUvc:Boolean,private val onGeometryChanged:(ViewfinderGeometry)->Unit
):TextureView(context),DisplayManager.DisplayListener{
    private val displays=requireNotNull(context.getSystemService(DisplayManager::class.java))
    private val main=Handler(Looper.getMainLooper())
    private var stream:Size?=null
    private var geometry:ViewfinderGeometry?=null
    init{isOpaque=false}
    @Volatile var displayRotation:Int=Surface.ROTATION_0
        private set
    var fillFrame:Boolean=false
        set(value){if(field!=value){field=value;refreshTransform()}}

    fun setStreamSize(size:Size){
        if(Looper.myLooper()!=Looper.getMainLooper()){post{setStreamSize(size)};return}
        stream=size
        refreshTransform()
    }

    fun sensorPointAt(x:Float,y:Float):Pair<Float,Float>?=geometry?.viewToBuffer(x,y)

    fun refreshTransform(){
        displayRotation=display?.rotation?:Surface.ROTATION_0
        val size=stream?:return
        if(width<=0||height<=0)return
        // USB frames are already in webcam coordinates and should stay upright if
        // the screen rotates independently of the external camera.
        val degrees=if(isUvc)0 else when(displayRotation){
            Surface.ROTATION_90->90;Surface.ROTATION_180->180;Surface.ROTATION_270->270;else->0
        }
        val g=ViewfinderGeometry(width,height,size.width,size.height,
            if(isUvc)0 else sensorDegrees,degrees,mirrored&&!isUvc,fillFrame)
        if(g==geometry)return
        val cx=width/2f;val cy=height/2f
        setTransform(Matrix().apply{
            // First undo TextureView's default nonuniform stretch in natural
            // orientation; sensor rotation and front mirroring are NOT repeated.
            setScale(g.naturalWidth/width,g.naturalHeight/height,cx,cy)
            postRotate(g.additionalRotation.toFloat(),cx,cy)
            postScale(g.uniformScale,g.uniformScale,cx,cy)
        })
        geometry=g
        onGeometryChanged(g)
    }
    override fun onAttachedToWindow(){
        super.onAttachedToWindow()
        displays.registerDisplayListener(this,main)
        refreshTransform()
    }
    override fun onDetachedFromWindow(){
        displays.unregisterDisplayListener(this)
        super.onDetachedFromWindow()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        super.onSizeChanged(w,h,oldw,oldh)
        refreshTransform()
    }
    override fun onDisplayChanged(displayId:Int){if(display?.displayId==displayId)refreshTransform()}
    override fun onDisplayAdded(displayId:Int)=Unit
    override fun onDisplayRemoved(displayId:Int)=Unit
}
