package com.lyd.cam

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.Size as UvcSize

enum class CaptureMode(val label: String) { PHOTO("Photo"), NIGHT("Night"), VIDEO("Video") }
data class CameraSource(val id: String, val label: String, val cameraId: String? = null,
                        val physicalId: String? = null, val usb: UsbDevice? = null)
data class StreamOption(val width: Int, val height: Int, val fps: Int = 0,
                        val format: Int? = null, val range: Range<Int>? = null) {
    val size get() = Size(width,height)
    val label: String get() = "${width} × $height" + if(fps > 0) " · $fps fps" + when(format) {
        UVCCamera.UVC_VS_FRAME_MJPEG -> " · MJPEG"
        UVCCamera.UVC_VS_FRAME_UNCOMPRESSED -> " · YUYV"
        null -> ""
        else -> " · UVC format $format"
    } else ""
    fun uvcSize() = UvcSize(requireNotNull(format),width,height,fps,listOf(fps))
}
class CameraCatalog(context: Context) {
    val manager = context.getSystemService(CameraManager::class.java)
    private val usb = context.getSystemService(UsbManager::class.java)
    fun discover(): List<CameraSource> {
        val result = mutableListOf<CameraSource>()
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        for(id in ids) runCatching {
            val c = manager.getCameraCharacteristics(id)
            result.add(CameraSource("camera:$id",label(c,id),id))
            c.physicalCameraIds.sorted().filter { it !in ids }.forEach { p ->
                val physical = manager.getCameraCharacteristics(p)
                result.add(CameraSource("camera:$id:$p",label(physical,p)+" · physical (parent $id)",id,p))
            }
        }
        usb.deviceList.values.filter { d ->
            d.deviceClass == UsbConstants.USB_CLASS_VIDEO || (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
        }.sortedBy { it.deviceName }.forEach { d ->
            result.add(CameraSource("usb:${d.deviceName}","USB · ${d.productName ?: "Camera"} · ${d.deviceName.substringAfterLast('/')}",usb=d))
        }
        return result
    }
    private fun label(c: CC,id: String): String {
        val facing = when(c.get(CC.LENS_FACING)) {
            CC.LENS_FACING_FRONT -> "Front"
            CC.LENS_FACING_BACK -> "Rear"
            CC.LENS_FACING_EXTERNAL -> "External (Camera2)"
            else -> "Camera"
        }
        val focal = c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.let { " · ${"%.1f".format(it)} mm" } ?: ""
        return "$facing · ID $id$focal"
    }
    fun characteristics(source: CameraSource): CC = manager.getCameraCharacteristics(source.physicalId ?: requireNotNull(source.cameraId))
    fun extension(source: CameraSource): Boolean = Build.VERSION.SDK_INT >= 31 && source.physicalId == null && runCatching {
        val e = manager.getCameraExtensionCharacteristics(requireNotNull(source.cameraId))
        CameraExtensionCharacteristics.EXTENSION_NIGHT in e.supportedExtensions &&
            e.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT,ImageFormat.JPEG).isNotEmpty() &&
            e.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT,SurfaceTexture::class.java).isNotEmpty()
    }.getOrDefault(false)
    fun flashCapabilities(source:CameraSource,mode:CaptureMode):FlashCapabilities {
        if(source.cameraId==null||mode==CaptureMode.NIGHT)return FlashCapabilities()
        return runCatching{
            val logical=manager.getCameraCharacteristics(source.cameraId)
            val keys=logical.availableCaptureRequestKeys.orEmpty()
            val flash=logical.get(CC.FLASH_INFO_AVAILABLE)==true &&
                android.hardware.camera2.CaptureRequest.FLASH_MODE in keys &&
                android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE in keys
            val ae=logical.get(CC.CONTROL_AE_AVAILABLE_MODES)?:intArrayOf()
            FlashCapabilities(flash,flash&&(mode==CaptureMode.VIDEO||android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH in ae))
        }.getOrDefault(FlashCapabilities())
    }
    fun options(source: CameraSource, mode: CaptureMode): List<StreamOption> {
        if(source.usb != null) return emptyList()
        val c = characteristics(source)
        val map = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        if(mode == CaptureMode.VIDEO) {
            val sizes = map.getOutputSizes(MediaRecorder::class.java).orEmpty()
            val ranges = c.get(CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc",true) } }
            return sizes.flatMap { size ->
                val duration = runCatching { map.getOutputMinFrameDuration(MediaRecorder::class.java,size) }.getOrDefault(0L)
                ranges.filter { it.upper in 15..60 && (duration == 0L || 1_000_000_000.0 / duration + 0.1 >= it.upper) }
                    .groupBy { it.upper }.mapNotNull { (fps, r) ->
                        if(encoders.none { e -> runCatching { e.getCapabilitiesForType("video/avc").videoCapabilities.areSizeAndRateSupported(size.width,size.height,fps.toDouble()) }.getOrDefault(false) }) null
                        else StreamOption(size.width,size.height,fps,range=r.maxBy { it.lower })
                    }
            }.distinctBy { Triple(it.width,it.height,it.fps) }.sortedWith(compareByDescending<StreamOption>{ it.width.toLong()*it.height }.thenByDescending { it.fps })
        }
        val extension = mode == CaptureMode.NIGHT && extension(source)
        val sizes = if(extension && Build.VERSION.SDK_INT >= 31) manager.getCameraExtensionCharacteristics(requireNotNull(source.cameraId))
            .getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT,ImageFormat.JPEG)
        else map.getOutputSizes(ImageFormat.JPEG).orEmpty().toList()
        return sizes.filter { mode != CaptureMode.NIGHT || extension || it.width.toLong()*it.height <= 12_500_000L }
            .distinct().sortedByDescending { it.width.toLong()*it.height }.map { StreamOption(it.width,it.height) }
    }
    fun previewSize(source: CameraSource, mode: CaptureMode, size: Size): Size {
        val c = characteristics(source)
        val map = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP)
        val list = if(mode == CaptureMode.NIGHT && extension(source) && Build.VERSION.SDK_INT >= 31)
            manager.getCameraExtensionCharacteristics(requireNotNull(source.cameraId)).getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT,SurfaceTexture::class.java)
        else map?.getOutputSizes(SurfaceTexture::class.java).orEmpty().toList()
        val ratio = size.width.toDouble()/size.height
        val small = list.filter { it.width <= 1920 && it.height <= 1080 }.ifEmpty { list }
        return small.sortedWith(compareBy<Size>{ kotlin.math.abs(it.width.toDouble()/it.height-ratio) }.thenByDescending { it.width.toLong()*it.height }).firstOrNull() ?: size
    }
}
