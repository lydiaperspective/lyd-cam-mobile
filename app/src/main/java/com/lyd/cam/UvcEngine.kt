package com.lyd.cam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.ICameraHelper
import com.herohan.uvcapp.IImageCapture
import com.herohan.uvcapp.VideoCapture
import com.serenegiant.usb.UVCCamera
import com.serenegiant.utils.UVCUtils
import java.io.File
import java.util.concurrent.Executors

class UvcEngine(
    context: Context, private val store: GalleryStore, private val device: UsbDevice,
    private val texture: SurfaceTexture, private val mode: CaptureMode, private val requested: StreamOption?,
    private val options: (List<StreamOption>,StreamOption)->Unit,
    private val status: (String)->Unit, private val ready: (Boolean)->Unit,
    private val busy: (Boolean)->Unit, private val recording: (Boolean)->Unit,
    private val focusInfo:(FocusCapabilities)->Unit,
    private val zoomInfo:(ZoomRange,Float)->Unit
) : CaptureEngine {
    private val main=Handler(Looper.getMainLooper())
    private val worker=Executors.newSingleThreadExecutor()
    private val helper: CameraHelper
    private val surface=Surface(texture)
    private var selected: StreamOption?=null
    private var closed=false
    private var opened=false
    private var capturing=false
    private var record=false
    private var stack: Bitmap?=null
    private var count=0
    private var focusCaps=FocusCapabilities()
    private var focusMinimum=0
    private var focusMaximum=0
    private var zoomLimits:UsbZoomLimits?=null
    private var pendingZoom:Int?=null
    private var appliedZoom:Int?=null
    private var zoomScheduled=false
    private val zoomUpdate=Runnable{zoomScheduled=false;flushZoom()}

    init {
        UVCUtils.init(context.applicationContext)
        helper=CameraHelper()
        helper.setStateCallback(object: ICameraHelper.StateCallback {
            override fun onAttach(d: UsbDevice) = Unit
            override fun onDeviceOpen(d: UsbDevice, first: Boolean) {
                if(!closed && d.deviceName==device.deviceName) {
                    if(requested==null) helper.openCamera() else helper.openCamera(requested.uvcSize())
                }
            }
            override fun onCameraOpen(d: UsbDevice) {
                if(closed || d.deviceName != device.deviceName) return
                opened=true
                val list=helper.supportedSizeList.orEmpty().flatMap { size ->
                    (size.fpsList.orEmpty()+size.fps).filter{it>0}.distinct().map { fps ->
                        StreamOption(size.width,size.height,fps,size.type)
                    }
                }.distinct().filter { it.format==UVCCamera.UVC_VS_FRAME_MJPEG || it.format==UVCCamera.UVC_VS_FRAME_UNCOMPRESSED }
                    .filter { mode!=CaptureMode.NIGHT || it.width.toLong()*it.height<=12_500_000 }
                    .sortedWith(compareByDescending<StreamOption>{it.width.toLong()*it.height}.thenByDescending{it.fps})
                if(list.isEmpty()) { status("No supported UVC MJPEG or YUYV stream");return }
                val actual=helper.previewSize?.let { StreamOption(it.width,it.height,it.fps,it.type) }
                val chosen=requested?.takeIf { it in list } ?: actual?.takeIf { it in list } ?: list.first()
                selected=chosen;options(list,chosen)
                texture.setDefaultBufferSize(chosen.width,chosen.height)
                if(actual!=chosen) helper.previewSize=chosen.uvcSize()
                helper.addSurface(surface,false)
                helper.startPreview()
                main.postDelayed({
                    if(!closed) {
                        val negotiated=helper.previewSize
                        if(negotiated!=null && negotiated.width==chosen.width && negotiated.height==chosen.height && negotiated.fps==chosen.fps && negotiated.type==chosen.format) {
                            readFocusControls();readZoomControls()
                            ready(true);status("USB · ${chosen.label}")
                        } else { ready(false);status("USB stream negotiation failed. Select a different format or resolution.") }
                    }
                },700)
            }
            override fun onCameraClose(d: UsbDevice) { opened=false; if(!closed) ready(false) }
            override fun onDeviceClose(d: UsbDevice) { if(!closed) {ready(false);status("USB camera closed")} }
            override fun onDetach(d: UsbDevice) { if(d.deviceName==device.deviceName && !closed) {ready(false);status("USB camera disconnected")} }
            override fun onCancel(d: UsbDevice) { if(!closed) status("USB permission denied") }
            override fun onError(d: UsbDevice,e: CameraException) { if(!closed) { ready(false);status(e.message ?: "USB camera open failed") } }
        })
        helper.selectDevice(device)
    }
    private fun readFocusControls(){
        focusCaps=runCatching{
            val control=requireNotNull(helper.uvcControl)
            val auto=control.isFocusAutoEnable
            val limits=if(control.isFocusAbsoluteEnable)control.updateFocusAbsoluteLimit() else null
            focusMinimum=limits?.getOrNull(0)?:0;focusMaximum=limits?.getOrNull(1)?:0
            val manual=focusMaximum>focusMinimum
            val fraction=if(manual)((control.focusAbsolute-focusMinimum).toFloat()/(focusMaximum-focusMinimum)).coerceIn(0f,1f) else 0f
            if(auto)control.setFocusAuto(true)
            FocusCapabilities(auto,manual,false,100f,"%",fraction)
        }.getOrDefault(FocusCapabilities())
        focusInfo(focusCaps)
    }
    private fun readZoomControls(){
        val measured=runCatching{
            val control=requireNotNull(helper.uvcControl)
            val bounds=if(control.isZoomAbsoluteEnable)control.updateZoomAbsoluteLimit()else null
            val limits=UsbZoomLimits.from(bounds?.getOrNull(0),bounds?.getOrNull(1))?:return@runCatching null
            val current=control.zoomAbsolute
            // Some webcams advertise a control but fail to return a usable value.
            if(current in limits.minimum..limits.maximum)limits to current else null
        }.getOrNull()
        zoomLimits=measured?.first
        appliedZoom=measured?.second
        if(measured!=null)zoomInfo(measured.first.range,measured.first.ratio(measured.second))
        else zoomInfo(ZoomRange(),1f)
    }
    private fun flushZoom(){
        main.removeCallbacks(zoomUpdate);zoomScheduled=false
        val target=pendingZoom?:return
        pendingZoom=null
        val limits=zoomLimits?:return
        if(closed||!opened||capturing)return
        try{
            val control=requireNotNull(helper.uvcControl)
            if(target!=appliedZoom){
                control.zoomAbsolute=target
                val actual=control.zoomAbsolute
                check(actual in limits.minimum..limits.maximum){"USB zoom control returned an invalid value"}
                appliedZoom=actual
            }
            zoomInfo(limits.range,limits.ratio(appliedZoom?:target))
        }catch(e:Exception){
            zoomInfo(limits.range,limits.ratio(appliedZoom?:limits.minimum))
            status(e.message?:"USB zoom adjustment unavailable")
        }
    }
    override fun setZoom(ratio:Float):Boolean{
        val limits=zoomLimits?:return false
        if(closed||!opened||capturing||!ratio.isFinite())return false
        pendingZoom=limits.raw(ratio)
        if(!zoomScheduled){zoomScheduled=true;main.postDelayed(zoomUpdate,40)}
        return true
    }
    override fun setFocus(auto:Boolean,fraction:Float) {
        if(closed||!opened || (auto&&!focusCaps.auto) || (!auto&&!focusCaps.manual))return
        runCatching{
            val control=requireNotNull(helper.uvcControl)
            if(focusCaps.auto)control.setFocusAuto(auto)
            if(!auto)control.focusAbsolute=(focusMinimum+fraction.coerceIn(0f,1f)*(focusMaximum-focusMinimum)).toInt()
        }.onFailure{status(it.message ?: "USB focus update failed")}
    }
    private fun fail(text:String) { capturing=false;busy(false);status(text) }
    override fun shutter(audio: Boolean) {
        if(closed || !opened || capturing) return
        flushZoom()
        if(mode==CaptureMode.VIDEO) {
            if(record) { helper.stopRecording();busy(true);return }
            val option=selected ?: return
            val f=store.temp("mp4")
            capturing=true;busy(true)
            helper.videoCaptureConfig=helper.videoCaptureConfig.setVideoFrameRate(option.fps).setAudioCaptureEnable(audio)
                .setBitRate((option.width.toLong()*option.height*option.fps/6).coerceIn(2_000_000L,80_000_000L).toInt())
            helper.startRecording(VideoCapture.OutputFileOptions.Builder(f).build(),object: VideoCapture.OnVideoCaptureCallback {
                override fun onStart() { record=true;capturing=false;if(!closed) {busy(false);recording(true);status("Recording USB video")} }
                override fun onVideoSaved(result: VideoCapture.OutputFileResults) {
                    record=false;capturing=false
                    if(!closed) { recording(false);busy(false) }
                    Thread { val text=runCatching { store.saveCapture(f) }.getOrElse { f.delete();it.message ?: "Save failed" };main.post { if(!closed) status(text) } }.start()
                }
                override fun onError(code:Int,message:String,cause:Throwable?) { f.delete();record=false;if(!closed) {recording(false);fail(message)} }
            })
        } else {
            capturing=true;busy(true);count=0;stack=null
            takeFrame()
        }
    }
    private fun takeFrame() {
        if(closed) return
        val file=store.temp("jpg")
        status(if(mode==CaptureMode.NIGHT) "Hold steady · ${count+1} / 4" else "Capturing…")
        helper.takePicture(IImageCapture.OutputFileOptions.Builder(file).build(),object: IImageCapture.OnImageCaptureCallback {
            override fun onImageSaved(output: IImageCapture.OutputFileResults) {
                if(closed) {file.delete();return}
                worker.execute {
                    try {
                        if(mode==CaptureMode.NIGHT) {
                            val b=BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply { inMutable=true }) ?: error("Unable to decode USB frame")
                            val acc=stack
                            if(acc==null) stack=b else {
                                try {
                                    check(b.width==acc.width && b.height==acc.height)
                                    val a=IntArray(b.width);val row=IntArray(b.width)
                                    for(y in 0 until b.height) {
                                        acc.getPixels(a,0,b.width,0,y,b.width,1);b.getPixels(row,0,b.width,0,y,b.width,1)
                                        for(x in a.indices) {
                                            fun avg(shift:Int)=(((a[x] ushr shift and 255)*count+(row[x] ushr shift and 255))/(count+1)) shl shift
                                            a[x]=0xff000000.toInt() or avg(16) or avg(8) or avg(0)
                                        };acc.setPixels(a,0,b.width,0,y,b.width,1)
                                    }
                                } finally { b.recycle() }
                            }
                            count++
                            if(count<4) {file.delete();main.post { if(!closed) main.postDelayed({takeFrame()},250) };return@execute}
                            file.outputStream().use { requireNotNull(stack).compress(Bitmap.CompressFormat.JPEG,96,it) }
                            stack?.recycle();stack=null
                        }
                        val result=store.saveCapture(file)
                        main.post { if(!closed) {capturing=false;busy(false);status(result)} }
                    } catch(e:Throwable) {file.delete();stack?.recycle();stack=null;main.post { if(!closed) fail(e.message ?: "USB capture failed") }}
                }
            }
            override fun onError(code:Int,message:String,cause:Throwable?) {file.delete();if(!closed) fail(message)}
        })
    }
    override fun close() {
        if(closed) return
        closed=true
        main.removeCallbacks(zoomUpdate);pendingZoom=null
        if(record) helper.stopRecording()
        helper.removeSurface(surface);helper.stopPreview();helper.setStateCallback(null);helper.release()
        main.postDelayed({surface.release()},500)
        worker.execute { stack?.recycle();stack=null };worker.shutdown()
    }
}
