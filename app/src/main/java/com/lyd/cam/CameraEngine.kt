package com.lyd.cam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.Executor

interface CaptureEngine {
    fun shutter(audio: Boolean = false)
    fun setFocus(auto: Boolean, fraction: Float) {}
    fun setFlash(mode:FlashMode) {}
    fun setZoom(ratio:Float):Boolean = false
    fun tapFocus(nx:Float,ny:Float):Boolean = false
    fun close()
}
class CameraEngine(
    private val context: Context, private val store: GalleryStore, private val catalog: CameraCatalog,
    private val source: CameraSource, private val mode: CaptureMode, private val option: StreamOption,
    texture: SurfaceTexture, private val rotation: () -> Int,
    private val status: (String) -> Unit, private val ready: (Boolean) -> Unit,
    private val busy: (Boolean) -> Unit, private val recording: (Boolean) -> Unit,
    private val focusInfo: (FocusCapabilities) -> Unit, private val focusFeedback: (FocusFeedback) -> Unit,
    private val zoomInfo: (ZoomRange,Float) -> Unit
) : CaptureEngine {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("lyd-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    @Volatile private var closed = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var extensionSession: CameraExtensionSession? = null
    private var reader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordingSurface: Surface? = null
    private var isRecording = false
    private var previewOpened = false
    private var capturing = false
    private var framesRemaining = 0
    private var stack: Bitmap? = null
    private var stackCount = 0
    private var stackOrientation = ExifInterface.ORIENTATION_NORMAL
    private val nativeNight = mode == CaptureMode.NIGHT && catalog.extension(source)
    private val characteristics = catalog.characteristics(source)
    private val requestKeys = characteristics.availableCaptureRequestKeys.orEmpty()
    private val activeArray=characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    private val zoomKeys:Set<CaptureRequest.Key<*>> = if(nativeNight){
        if(Build.VERSION.SDK_INT>=33)runCatching{
            catalog.manager.getCameraExtensionCharacteristics(requireNotNull(source.cameraId))
                .getAvailableCaptureRequestKeys(CameraExtensionCharacteristics.EXTENSION_NIGHT)
                .toSet()
        }.getOrDefault(emptySet()) else emptySet()
    }else requestKeys.toSet()
    private val zoomConfig=characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE).let{range->
        ZoomConfiguration.select(CaptureRequest.CONTROL_ZOOM_RATIO in zoomKeys,range?.lower,range?.upper,
            CaptureRequest.SCALER_CROP_REGION in zoomKeys&&activeArray!=null,
            characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM))
    }
    private var zoomRatio=zoomConfig.range.normal
    private var appliedZoom=zoomRatio
    private var zoomPending=false
    private val zoomUpdate=Runnable{zoomPending=false;applyPendingZoom()}

    private val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
    private val minFocus = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    private fun canControl(key:CaptureRequest.Key<*>)=key in requestKeys
    private val afPreferred = (listOf(if(mode==CaptureMode.VIDEO)CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
        CaptureRequest.CONTROL_AF_MODE_AUTO,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,CaptureRequest.CONTROL_AF_MODE_MACRO)
        .firstOrNull{it in afModes})
    private val focusCapabilities=FocusCapabilities(
        auto=!nativeNight && afPreferred!=null && canControl(CaptureRequest.CONTROL_AF_MODE),
        manual=!nativeNight && minFocus>0f && CaptureRequest.CONTROL_AF_MODE_OFF in afModes &&
            canControl(CaptureRequest.CONTROL_AF_MODE) && canControl(CaptureRequest.LENS_FOCUS_DISTANCE),
        tap=!nativeNight && afPreferred!=null && canControl(CaptureRequest.CONTROL_AF_MODE) && canControl(CaptureRequest.CONTROL_AF_TRIGGER) &&
            canControl(CaptureRequest.CONTROL_AF_REGIONS) && (characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF)?:0)>0,
        maximum=minFocus)
    private val flashCapabilities=catalog.flashCapabilities(source,mode)
    private var flashMode=FlashMode.OFF
    private var autoVideoTorch=false
    private var lastExposure:Long?=null
    private var lastIso:Int?=null
    private var aeFlashRequired=false
    private var pendingAutoPhoto=false
    private var sawPrecapture=false
    private var precaptureCycle=0L
    private var focusAuto=focusCapabilities.auto
    private var focusFraction=0f
    private var focusArea: MeteringRectangle?=null
    private var focusCycle=0L
    private var cropRegion:Rect?=null
    private val focusUpdate = Runnable { if(!closed && session!=null) runCatching { repeatPreview() }.onFailure{emit(it.message ?: "Focus update failed")} }
    private var lastFeedback=FocusFeedback.IDLE
    private fun zoomCrop():Rect?{
        val active=activeArray?:return null
        val crop=ZoomMath.centerCrop(active.left,active.top,active.width(),active.height(),zoomRatio)
        return Rect(crop.left,crop.top,crop.right,crop.bottom)
    }
    private fun applyZoom(req:CaptureRequest.Builder){
        when(zoomConfig.method){
            ZoomMethod.RATIO->req.set(CaptureRequest.CONTROL_ZOOM_RATIO,zoomRatio)
            ZoomMethod.CROP->zoomCrop()?.let{req.set(CaptureRequest.SCALER_CROP_REGION,it)}
            ZoomMethod.NONE->Unit
        }
    }
    private fun repeatExtensionPreview(){
        if(Build.VERSION.SDK_INT>=31){
            val req=makeRequest(CameraDevice.TEMPLATE_PREVIEW).apply{addTarget(preview);applyZoom(this)}.build()
            requireNotNull(extensionSession).setRepeatingRequest(req,executor,object:CameraExtensionSession.ExtensionCaptureCallback(){})
        }
    }
    private fun applyPendingZoom(){
        if(closed||capturing||zoomRatio==appliedZoom)return
        if(session==null&&extensionSession==null)return
        try{
            if(nativeNight)repeatExtensionPreview()else repeatPreview()
            appliedZoom=zoomRatio
        }catch(e:Exception){
            zoomRatio=appliedZoom
            main.post{if(!closed)zoomInfo(zoomConfig.range,appliedZoom)}
            emit(e.message?:"Zoom adjustment unavailable")
        }
    }
    private fun flushZoom(){
        handler.removeCallbacks(zoomUpdate);zoomPending=false;applyPendingZoom()
    }
    override fun setZoom(ratio:Float):Boolean{
        if(closed||!zoomConfig.range.available||!ratio.isFinite())return false
        handler.post{
            if(closed||capturing)return@post
            val next=zoomConfig.range.clamp(ratio)
            if(next==zoomRatio)return@post
            // An old tap-to-focus region refers to the old field of view.
            // Resume continuous AF without changing the user's AF/MF selection.
            if(focusArea!=null){
                runCatching{session?.capture(previewRequest(trigger=CaptureRequest.CONTROL_AF_TRIGGER_CANCEL),previewCallback,handler)}
                focusArea=null;focusCycle++;feedback(FocusFeedback.IDLE)
            }
            zoomRatio=next
            if(!zoomPending){zoomPending=true;handler.postDelayed(zoomUpdate,24)}
        }
        return true
    }
    private fun feedback(value:FocusFeedback){if(value!=lastFeedback){lastFeedback=value;main.post{if(!closed)focusFeedback(value)}}}
    private val previewCallback=object:CameraCaptureSession.CaptureCallback(){
        override fun onCaptureCompleted(session:CameraCaptureSession,request:CaptureRequest,result:TotalCaptureResult){
            cropRegion=result.get(CaptureResult.SCALER_CROP_REGION)
            lastExposure=result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            lastIso=result.get(CaptureResult.SENSOR_SENSITIVITY)
            val ae=result.get(CaptureResult.CONTROL_AE_STATE)
            aeFlashRequired=ae==CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
            if(pendingAutoPhoto){
                if(ae==CaptureResult.CONTROL_AE_STATE_PRECAPTURE||ae==CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)sawPrecapture=true
                else if(sawPrecapture && ae!=CaptureResult.CONTROL_AE_STATE_SEARCHING)finishAutoPhoto()
            }
            if(focusArea!=null && request.tag==focusCycle) {
                val state=result.get(CaptureResult.CONTROL_AF_STATE)
                when(state){
                    CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> feedback(FocusFeedback.FOCUSED)
                    CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> feedback(FocusFeedback.FAILED)
                    CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> feedback(FocusFeedback.SEARCHING)
                }
            }
        }
    }
    private fun makeRequest(template:Int):CaptureRequest.Builder =
        requireNotNull(device).createCaptureRequest(template)
    private fun <T> focusKey(req:CaptureRequest.Builder,key:CaptureRequest.Key<T>,value:T){
        if(key in requestKeys) req.set(key,value)
    }
    val previewSize = catalog.previewSize(source,mode,option.size)
    private val preview: Surface
    init {
        texture.setDefaultBufferSize(previewSize.width,previewSize.height)
        preview = Surface(texture)
        main.post{if(!closed){focusInfo(focusCapabilities);zoomInfo(zoomConfig.range,zoomRatio)}}
        open()
    }
    private fun emit(text: String) { main.post { if(!closed) status(text) } }
    private fun setReady(value: Boolean) { main.post { if(!closed) ready(value) } }
    private fun setBusy(value: Boolean) { capturing = value; main.post { if(!closed) busy(value) } }
    private fun setRecording(value: Boolean) { isRecording=value; main.post { if(!closed) recording(value) } }
    private fun failed(t: Throwable) {
        pendingAutoPhoto=false;framesRemaining=0; stack?.recycle(); stack=null
        setBusy(false); emit(t.message ?: "Camera operation failed")
    }
    @SuppressLint("MissingPermission")
    private fun open() {
        handler.post {
            try { catalog.manager.openCamera(requireNotNull(source.cameraId),object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if(closed) { camera.close(); return }
                    device=camera
                    try { configure() } catch(t: Throwable) { failed(t) }
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); device=null; setReady(false); failed(IllegalStateException("Camera disconnected")) }
                override fun onError(camera: CameraDevice,error: Int) { camera.close();device=null;setReady(false);failed(IllegalStateException("Camera unavailable (error $error)")) }
            },handler) } catch(t: Throwable) { failed(t) }
        }
    }
    private fun output(s: Surface): OutputConfiguration = OutputConfiguration(s)
    private fun configure(record: Surface? = null, after: (() -> Unit)? = null) {
        val cam = requireNotNull(device)
        setReady(false)
        session?.close();session=null
        if(Build.VERSION.SDK_INT >= 31) extensionSession?.close()
        extensionSession=null
        reader?.close();reader=null
        if(mode != CaptureMode.VIDEO) {
            reader=ImageReader.newInstance(option.width,option.height,ImageFormat.JPEG,2).also { r ->
                r.setOnImageAvailableListener({ ir ->
                    val image = runCatching { ir.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    val bytes = image.use { val b = it.planes[0].buffer; ByteArray(b.remaining()).also(b::get) }
                    if(capturing && framesRemaining > 0) {
                        try { receive(bytes) } catch(t: Throwable) { failed(t) }
                    }
                },handler)
            }
        }
        val outputs = listOfNotNull(preview,reader?.surface,record)
        if(nativeNight && Build.VERSION.SDK_INT >= 31) {
            val config = ExtensionSessionConfiguration(CameraExtensionCharacteristics.EXTENSION_NIGHT,
                outputs.map(::output),executor,object: CameraExtensionSession.StateCallback() {
                    override fun onConfigured(s: CameraExtensionSession) {
                        if(closed) { s.close();return };extensionSession=s
                        try {
                            repeatExtensionPreview()
                            appliedZoom=zoomRatio
                            setReady(true);emit("Device night processing ready")
                        } catch(t: Throwable) { failed(t) }
                    }
                    override fun onConfigureFailed(s: CameraExtensionSession) { s.close();failed(IllegalStateException("Night extension configuration failed. Change resolution or camera.")) }
                })
            cam.createExtensionSession(config)
        } else {
            cam.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,outputs.map(::output),executor,
                object: CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if(closed) { s.close();return }
                        session=s
                        try {
                            repeatPreview(record)
                            appliedZoom=zoomRatio
                            if(focusArea!=null && focusCapabilities.tap) {
                                s.capture(previewRequest(record,CaptureRequest.CONTROL_AF_TRIGGER_START),previewCallback,handler)
                            }
                            after?.invoke()
                            setReady(true)
                            if(!previewOpened){previewOpened=true;if(record==null)emit("")}
                        } catch(t: Throwable) { cleanupRecorder(false);failed(t) }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        s.close();cleanupRecorder(false);failed(IllegalStateException("Unsupported stream combination. Try a smaller resolution or another lens."))
                    }
                }))
        }
    }
    private fun previewRequest(record:Surface?=recordingSurface, trigger:Int=CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
                               aeTrigger:Int=CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE): CaptureRequest {
        val req=makeRequest(if(record!=null||mode==CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        req.addTarget(preview);record?.let(req::addTarget)
        applyControls(req)
        if(focusCapabilities.tap)focusKey(req,CaptureRequest.CONTROL_AF_TRIGGER,trigger)
        if(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER in requestKeys)req.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,aeTrigger)
        req.setTag(focusCycle)
        return req.build()
    }
    private fun repeatPreview(record:Surface?=recordingSurface) {
        requireNotNull(session).setRepeatingRequest(previewRequest(record),previewCallback,handler)
    }
    private fun applyControls(req: CaptureRequest.Builder) {
        req.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO)
        // We handle the display orientation ourselves. Disable the optional
        // backwards-compatibility rotate-and-crop transform where supported.
        if(Build.VERSION.SDK_INT>=31 &&
            CaptureRequest.SCALER_ROTATE_AND_CROP in requestKeys &&
            CaptureRequest.SCALER_ROTATE_AND_CROP_NONE in (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)?:intArrayOf())){
            req.set(CaptureRequest.SCALER_ROTATE_AND_CROP,CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
        }
        applyZoom(req)
        if(flashCapabilities.available){
            val autoStill=mode==CaptureMode.PHOTO && flashMode==FlashMode.AUTO && flashCapabilities.automatic
            req.set(CaptureRequest.CONTROL_AE_MODE,if(autoStill)CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)
            val torch=flashMode==FlashMode.ON || (mode==CaptureMode.VIDEO && flashMode==FlashMode.AUTO && autoVideoTorch)
            req.set(CaptureRequest.FLASH_MODE,if(torch)CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        }
        if(!focusAuto&&focusCapabilities.manual) {
            focusKey(req,CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_OFF)
            focusKey(req,CaptureRequest.LENS_FOCUS_DISTANCE,focusFraction*minFocus)
        } else if(focusCapabilities.auto) {
            val af=if(focusArea!=null&&CaptureRequest.CONTROL_AF_MODE_AUTO in afModes)CaptureRequest.CONTROL_AF_MODE_AUTO else afPreferred!!
            focusKey(req,CaptureRequest.CONTROL_AF_MODE,af)
            if(focusCapabilities.tap) {
                val region=focusArea
                if(region!=null)focusKey(req,CaptureRequest.CONTROL_AF_REGIONS,arrayOf(region))
                else {
                    val active=characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if(active!=null)focusKey(req,CaptureRequest.CONTROL_AF_REGIONS,arrayOf(MeteringRectangle(active,0)))
                }
            }
        }
        if(mode==CaptureMode.VIDEO) option.range?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,it) }
        if(mode==CaptureMode.NIGHT) {
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.minByOrNull { it.lower }?.let {
                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,it)
            }
        }
    }
    override fun setFlash(mode:FlashMode) {
        handler.post{
            if(closed||!flashCapabilities.available||(mode==FlashMode.AUTO&&!flashCapabilities.automatic)||capturing)return@post
            flashMode=mode
            autoVideoTorch=this.mode==CaptureMode.VIDEO&&mode==FlashMode.AUTO&&isRecording&&FlashMath.lowLight(lastExposure,lastIso,aeFlashRequired)
            if(session!=null)runCatching{repeatPreview()}.onFailure{emit(it.message ?: "Flash setting unavailable")}
        }
    }
    private fun startAutoPhoto() {
        setBusy(true);pendingAutoPhoto=true;sawPrecapture=false;precaptureCycle++
        val cycle=precaptureCycle
        emit("Metering automatic flash…")
        try{
            requireNotNull(session).capture(previewRequest(aeTrigger=CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START),previewCallback,handler)
            handler.postDelayed({if(pendingAutoPhoto&&precaptureCycle==cycle)finishAutoPhoto()},1800)
        }catch(e:Exception){failed(e)}
    }
    private fun finishAutoPhoto(){
        if(!pendingAutoPhoto||closed)return
        pendingAutoPhoto=false
        try{captureStill()}catch(e:Exception){failed(e)}
    }
    override fun setFocus(auto:Boolean,fraction:Float){
        handler.post{
            if(closed||nativeNight||(auto&&!focusCapabilities.auto)||(!auto&&!focusCapabilities.manual)) return@post
            val wasTapped=focusArea!=null
            // Cancel a prior AF lock when returning to continuous AF or switching to MF.
            if(wasTapped&&session!=null)runCatching{session?.capture(previewRequest(trigger=CaptureRequest.CONTROL_AF_TRIGGER_CANCEL),previewCallback,handler)}
            focusAuto=auto;focusFraction=fraction.coerceIn(0f,1f);focusArea=null;focusCycle++
            feedback(FocusFeedback.IDLE)
            handler.removeCallbacks(focusUpdate);handler.postDelayed(focusUpdate,35)
        }
    }
    override fun tapFocus(nx:Float,ny:Float):Boolean {
        if(closed || !focusCapabilities.tap) return false
        handler.post {
            if(closed||!focusAuto||capturing||session==null)return@post
            try {
                flushZoom()
                val active=requireNotNull(activeArray)
                // With CONTROL_ZOOM_RATIO, Camera2 metering coordinates already
                // describe the zoomed field of view. Never apply the zoom twice.
                // For legacy digital crops use the requested region immediately.
                val requestedCrop=if(zoomConfig.method==ZoomMethod.CROP)zoomCrop()else cropRegion
                val crop=Rect(requestedCrop ?: active).apply{if(!intersect(active))set(active)}
                val (x,y)=FocusMath.sensorPoint(nx,ny,crop.left,crop.top,crop.width(),crop.height(),previewSize.width,previewSize.height)
                val rw=(crop.width()/10).coerceIn(1,crop.width());val rh=(crop.height()/10).coerceIn(1,crop.height())
                val left=(x-rw/2).coerceIn(crop.left,crop.right-rw)
                val top=(y-rh/2).coerceIn(crop.top,crop.bottom-rh)
                val s=requireNotNull(session)
                // Reset prior AF, then configure the tapped region and trigger a new scan.
                s.capture(previewRequest(trigger=CaptureRequest.CONTROL_AF_TRIGGER_CANCEL),previewCallback,handler)
                focusArea=MeteringRectangle(left,top,rw,rh,MeteringRectangle.METERING_WEIGHT_MAX)
                focusCycle++;lastFeedback=FocusFeedback.IDLE;feedback(FocusFeedback.SEARCHING)
                repeatPreview()
                s.capture(previewRequest(trigger=CaptureRequest.CONTROL_AF_TRIGGER_START),previewCallback,handler)
                val cycle=focusCycle
                handler.postDelayed({if(focusCycle==cycle&&focusArea!=null)feedback(FocusFeedback.IDLE)},2500)
            }catch(e:Exception){feedback(FocusFeedback.FAILED);emit(e.message ?: "Tap focus unavailable")}
        }
        return true
    }
    private fun orientation(): Int {
        val sensor=characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val degrees=when(rotation()) { Surface.ROTATION_90->90;Surface.ROTATION_180->180;Surface.ROTATION_270->270;else->0 }
        val front=characteristics.get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT
        return ViewfinderOrientation.captureDegrees(sensor,degrees,front)
    }
    override fun shutter(audio: Boolean) {
        handler.post {
            if(closed || capturing) return@post
            try {
                flushZoom()
                if(mode==CaptureMode.VIDEO) {
                    if(isRecording) stopRecording() else startRecording(audio)
                } else {
                    if(mode==CaptureMode.PHOTO&&flashMode==FlashMode.AUTO&&flashCapabilities.automatic&&
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER in requestKeys)startAutoPhoto() else captureStill()
                }
            } catch(t: Throwable) { cleanupRecorder(false);failed(t) }
        }
    }
    private fun captureStill() {
        val surface=requireNotNull(reader).surface
        setBusy(true)
        framesRemaining=if(mode==CaptureMode.NIGHT && !nativeNight) 4 else 1
        stackCount=0
        val req=makeRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(surface);set(CaptureRequest.JPEG_ORIENTATION,orientation())
            if(nativeNight)applyZoom(this)else applyControls(this)
        }.build()
        emit(if(mode==CaptureMode.NIGHT) "Hold steady — capturing night image" else "Capturing…")
        if(nativeNight && Build.VERSION.SDK_INT>=31) requireNotNull(extensionSession).capture(req,executor,object: CameraExtensionSession.ExtensionCaptureCallback(){
            override fun onCaptureFailed(session: CameraExtensionSession,request: CaptureRequest) { failed(IllegalStateException("Night capture failed")) }
        }) else {
            val s=requireNotNull(session)
            val cb=object: CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(session: CameraCaptureSession,request: CaptureRequest,failure: CaptureFailure) { failed(IllegalStateException("Capture failed")) }
            }
            if(framesRemaining==1) s.capture(req,cb,handler) else s.captureBurst(List(framesRemaining){req},cb,handler)
        }
        handler.postDelayed({ if(capturing && framesRemaining>0) failed(IllegalStateException("Capture timed out")) },30_000)
    }
    private fun receive(bytes: ByteArray) {
        framesRemaining--
        val temp=store.temp("jpg")
        try {
            temp.writeBytes(bytes)
            if(mode==CaptureMode.NIGHT && !nativeNight) {
                val b=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply { inMutable=true }) ?: error("Unable to decode night frame")
                if(stack==null) {
                    stack=b;stackCount=1
                    stackOrientation=ExifInterface(temp).getAttributeInt(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL)
                } else {
                    val acc=requireNotNull(stack)
                    try {
                        check(acc.width==b.width && acc.height==b.height)
                        val a=IntArray(b.width);val row=IntArray(b.width)
                        for(y in 0 until b.height) {
                            acc.getPixels(a,0,b.width,0,y,b.width,1); b.getPixels(row,0,b.width,0,y,b.width,1)
                            for(x in a.indices) {
                                val p=a[x];val q=row[x]; val n=stackCount+1
                                fun avg(shift: Int)=(((p ushr shift and 255)*stackCount+(q ushr shift and 255))/n) shl shift
                                a[x]=0xff000000.toInt() or avg(16) or avg(8) or avg(0)
                            }
                            acc.setPixels(a,0,b.width,0,y,b.width,1)
                        }
                        stackCount++
                    } finally { b.recycle() }
                }
                if(framesRemaining>0) { emit("Night capture · $stackCount / 4"); return }
                temp.outputStream().use { requireNotNull(stack).compress(Bitmap.CompressFormat.JPEG,96,it) }
                stack?.recycle();stack=null
                ExifInterface(temp).apply { setAttribute(ExifInterface.TAG_ORIENTATION,stackOrientation.toString());saveAttributes() }
            }
            emit(store.saveCapture(temp));setBusy(false)
        } finally { temp.delete() }
    }
    @Suppress("DEPRECATION")
    private fun startRecording(audio: Boolean) {
        setBusy(true)
        if(flashMode==FlashMode.AUTO)autoVideoTorch=FlashMath.lowLight(lastExposure,lastIso,aeFlashRequired)
        val f=store.temp("mp4");recordingFile=f
        val r=if(Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        recorder=r
        if(audio) r.setAudioSource(MediaRecorder.AudioSource.MIC)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setVideoSize(option.width,option.height);r.setVideoFrameRate(option.fps)
        r.setVideoEncodingBitRate((option.width.toLong()*option.height*option.fps/6).coerceIn(2_000_000L,80_000_000L).toInt())
        if(audio) { r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);r.setAudioSamplingRate(48000);r.setAudioEncodingBitRate(128000) }
        r.setOrientationHint(orientation());r.setOutputFile(f.absolutePath);r.prepare()
        recordingSurface=r.surface
        configure(recordingSurface) { r.start();setRecording(true);setBusy(false);emit("Recording") }
    }
    private fun stopRecording() {
        setBusy(true)
        session?.stopRepeating()
        cleanupRecorder(true)
        configure()
        setBusy(false)
    }
    private fun cleanupRecorder(save: Boolean) {
        val r=recorder;recorder=null
        val f=recordingFile;recordingFile=null
        val recorded=if(r!=null && isRecording && save) runCatching { r.stop() }.isSuccess else false
        runCatching { r?.reset() };runCatching { r?.release() }
        recordingSurface?.release();recordingSurface=null
        setRecording(false);autoVideoTorch=false
        if(f!=null) {
            if(recorded) runCatching { store.saveCapture(f) }.onSuccess(::emit).onFailure(::failed)
            else { f.delete();if(save) emit("Recording was too short or failed") }
        }
    }
    override fun close() {
        if(closed) return
        closed=true
        handler.removeCallbacks(zoomUpdate)
        handler.post {
            runCatching { session?.stopRepeating() }
            cleanupRecorder(isRecording)
            session?.close()
            if(Build.VERSION.SDK_INT>=31) extensionSession?.close()
            device?.close();reader?.close();preview.release()
            stack?.recycle();stack=null
            thread.quitSafely()
        }
    }
}
