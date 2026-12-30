package com.lyd.cam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Range
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.min

interface CaptureEngine {
    fun shutter(audio: Boolean = false)
    fun close()
}
class CameraEngine(
    private val context: Context, private val store: GalleryStore, private val catalog: CameraCatalog,
    private val source: CameraSource, private val mode: CaptureMode, private val option: StreamOption,
    texture: SurfaceTexture, private val rotation: () -> Int,
    private val status: (String) -> Unit, private val ready: (Boolean) -> Unit,
    private val busy: (Boolean) -> Unit, private val recording: (Boolean) -> Unit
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
    private var capturing = false
    private var framesRemaining = 0
    private var stack: Bitmap? = null
    private var stackCount = 0
    private var stackOrientation = ExifInterface.ORIENTATION_NORMAL
    private val nativeNight = mode == CaptureMode.NIGHT && catalog.extension(source)
    private val characteristics = catalog.characteristics(source)
    val previewSize = catalog.previewSize(source,mode,option.size)
    private val preview: Surface
    init {
        texture.setDefaultBufferSize(previewSize.width,previewSize.height)
        preview = Surface(texture)
        open()
    }
    private fun emit(text: String) { main.post { if(!closed) status(text) } }
    private fun setReady(value: Boolean) { main.post { if(!closed) ready(value) } }
    private fun setBusy(value: Boolean) { capturing = value; main.post { if(!closed) busy(value) } }
    private fun setRecording(value: Boolean) { isRecording=value; main.post { if(!closed) recording(value) } }
    private fun failed(t: Throwable) {
        framesRemaining=0; stack?.recycle(); stack=null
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
    private fun output(s: Surface): OutputConfiguration = OutputConfiguration(s).apply {
        source.physicalId?.let { setPhysicalCameraId(it) }
    }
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
                            s.setRepeatingRequest(cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(preview) }.build(),
                                executor,object: CameraExtensionSession.ExtensionCaptureCallback(){})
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
                            val req=cam.createCaptureRequest(if(record != null || mode==CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                            req.addTarget(preview);record?.let(req::addTarget)
                            applyControls(req)
                            s.setRepeatingRequest(req.build(),null,handler)
                            after?.invoke()
                            setReady(true)
                        } catch(t: Throwable) { cleanupRecorder(false);failed(t) }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        s.close();cleanupRecorder(false);failed(IllegalStateException("Unsupported stream combination. Try a smaller resolution or another lens."))
                    }
                }))
        }
    }
    private fun applyControls(req: CaptureRequest.Builder) {
        req.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO)
        val af = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES).orEmpty()
        val preferred = if(mode==CaptureMode.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        if(preferred in af) req.set(CaptureRequest.CONTROL_AF_MODE,preferred)
        if(mode==CaptureMode.VIDEO) option.range?.let { req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,it) }
        if(mode==CaptureMode.NIGHT) {
            characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.minByOrNull { it.lower }?.let {
                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,it)
            }
        }
    }
    private fun orientation(): Int {
        val sensor=characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val degrees=when(rotation()) { Surface.ROTATION_90->90;Surface.ROTATION_180->180;Surface.ROTATION_270->270;else->0 }
        val front=characteristics.get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT
        return (sensor + (if(front) degrees else -degrees) + 360) % 360
    }
    override fun shutter(audio: Boolean) {
        handler.post {
            if(closed || capturing) return@post
            try {
                if(mode==CaptureMode.VIDEO) {
                    if(isRecording) stopRecording() else startRecording(audio)
                } else {
                    val cam=requireNotNull(device)
                    val surface=requireNotNull(reader).surface
                    setBusy(true)
                    framesRemaining=if(mode==CaptureMode.NIGHT && !nativeNight) 4 else 1
                    stackCount=0
                    val req=cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(surface);set(CaptureRequest.JPEG_ORIENTATION,orientation())
                        if(!nativeNight) applyControls(this)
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
            } catch(t: Throwable) { cleanupRecorder(false);failed(t) }
        }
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
        setRecording(false)
        if(f!=null) {
            if(recorded) runCatching { store.saveCapture(f) }.onSuccess(::emit).onFailure(::failed)
            else { f.delete();if(save) emit("Recording was too short or failed") }
        }
    }
    override fun close() {
        if(closed) return
        closed=true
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
