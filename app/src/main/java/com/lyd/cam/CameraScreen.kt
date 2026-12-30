package com.lyd.cam

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbManager
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.max

@Composable fun Started(): Boolean {
    val owner=LocalLifecycleOwner.current
    var started by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(owner) {
        val observer=LifecycleEventObserver { _, _ -> started=owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        owner.lifecycle.addObserver(observer);onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return started
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun CameraScreen(activity: MainActivity,store: GalleryStore,openGallery:(Boolean)->Unit,openSettings:()->Unit) {
    val context=LocalContext.current
    val prefs=remember { context.getSharedPreferences("settings",Context.MODE_PRIVATE) }
    val catalog=remember { CameraCatalog(context) }
    val started=Started()
    var permitted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){permitted=it}
    var sourceList by remember { mutableStateOf(catalog.discover()) }
    var sourceId by remember { mutableStateOf(prefs.getString("cameraId",null)) }
    val source=sourceList.firstOrNull{it.id==sourceId} ?: sourceList.firstOrNull()
    var mode by remember { mutableStateOf(CaptureMode.PHOTO) }
    var usbOptions by remember(source?.id,mode){mutableStateOf(emptyList<StreamOption>())}
    var usbRequested by remember(source?.id,mode){mutableStateOf<StreamOption?>(null)}
    var usbActual by remember(source?.id,mode){mutableStateOf<StreamOption?>(null)}
    val phoneOptions=remember(source?.id,mode){source?.let{runCatching { catalog.options(it,mode) }.getOrDefault(emptyList())}.orEmpty()}
    val phoneDefault=phoneOptions.firstOrNull { if(mode==CaptureMode.VIDEO) it.width==1920 && it.height==1080 && it.fps==30 else it.width.toLong()*it.height <= 50_000_000 } ?: phoneOptions.firstOrNull()
    var phoneSelected by remember(source?.id,mode){mutableStateOf(phoneDefault)}
    val option=if(source?.usb!=null) usbActual else phoneSelected
    val options=if(source?.usb!=null) usbOptions else phoneOptions
    var engine by remember {mutableStateOf<CaptureEngine?>(null)}
    var ready by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var recording by remember {mutableStateOf(false)}
    var status by remember {mutableStateOf("Opening camera…")}
    var panel by remember {mutableStateOf<String?>(null)}
    var grid by remember {mutableStateOf(prefs.getBoolean("grid",false))}
    var audio by remember {mutableStateOf(prefs.getBoolean("audio",true))}
    var restart by remember {mutableIntStateOf(0)}
    val micPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted -> engine?.shutter(granted)}
    LaunchedEffect(Unit){if(!permitted) permission.launch(Manifest.permission.CAMERA)}
    DisposableEffect(context,catalog,permitted) {
        val refresh={sourceList=catalog.discover()}
        val receiver=object:BroadcastReceiver(){ override fun onReceive(c:Context?,i:Intent?) {refresh()} }
        ContextCompat.registerReceiver(context,receiver,IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        },ContextCompat.RECEIVER_EXPORTED)
        val callback=object:CameraManager.AvailabilityCallback(){override fun onCameraAvailable(cameraId:String){refresh()}}
        runCatching{catalog.manager.registerAvailabilityCallback(callback,android.os.Handler(android.os.Looper.getMainLooper()))}
        onDispose {context.unregisterReceiver(receiver);runCatching{catalog.manager.unregisterAvailabilityCallback(callback)}}
    }
    LaunchedEffect(permitted,started){if(started) {permitted=ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;sourceList=catalog.discover()}}
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if(permitted && source!=null && started && (source.usb!=null || phoneSelected!=null)) {
            key(source.id,mode,phoneSelected,usbRequested,restart) {
                var localEngine by remember {mutableStateOf<CaptureEngine?>(null)}
                DisposableEffect(Unit) {
                    ready=false;busy=false;recording=false;status="Opening camera…"
                    onDispose {localEngine?.close(); if(engine===localEngine) engine=null}
                }
                AndroidView(factory={c ->
                    TextureView(c).apply {
                        var dimensions: android.util.Size?=null
                        fun transform() {
                            val size=dimensions ?: return
                            if(width<=0 || height<=0) return
                            val w=width.toFloat();val h=height.toFloat()
                            val chars=source.cameraId?.let { runCatching{catalog.characteristics(source)}.getOrNull() }
                            val sensor=chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                            val front=chars?.get(CameraCharacteristics.LENS_FACING)==CameraCharacteristics.LENS_FACING_FRONT
                            val displayDegrees=when(display?.rotation){Surface.ROTATION_90->90;Surface.ROTATION_180->180;Surface.ROTATION_270->270;else->0}
                            val angle=if(source.usb!=null) 0 else (sensor+ (if(front) displayDegrees else -displayDegrees)+360)%360
                            val rotated=angle==90||angle==270
                            val rw=if(rotated) size.height else size.width
                            val rh=if(rotated) size.width else size.height
                            val scale=max(w/rw,h/rh)
                            setTransform(Matrix().apply {
                                setScale(size.width/w,size.height/h,w/2,h/2)
                                postRotate(angle.toFloat(),w/2,h/2)
                                postScale(scale,scale,w/2,h/2)
                                if(front) postScale(-1f,1f,w/2,h/2)
                            })
                        }
                        surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(t:SurfaceTexture,w:Int,h:Int) {
                                runCatching {
                                    val next=if(source.usb!=null) UvcEngine(c,store,source.usb,t,mode,usbRequested,
                                        { list,chosen ->usbOptions=list;usbActual=chosen;dimensions=chosen.size;transform() },
                                        {status=it},{ready=it},{busy=it},{recording=it})
                                    else CameraEngine(c,store,catalog,source,mode,requireNotNull(phoneSelected),t,
                                        {display?.rotation ?: Surface.ROTATION_0},{status=it},{ready=it},{busy=it},{recording=it}).also {dimensions=it.previewSize;transform()}
                                    localEngine=next;engine=next
                                }.onFailure {status=it.message ?: "Unable to open camera"}
                            }
                            override fun onSurfaceTextureSizeChanged(t:SurfaceTexture,w:Int,h:Int){transform()}
                            override fun onSurfaceTextureDestroyed(t:SurfaceTexture):Boolean {localEngine?.close();if(engine===localEngine)engine=null;localEngine=null;return true}
                            override fun onSurfaceTextureUpdated(t:SurfaceTexture)=Unit
                        }
                    }
                },modifier=Modifier.fillMaxSize())
            }
        } else Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
            Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(24.dp)) {
                Icon(Icons.Default.CameraAlt,null,tint=Color.White.copy(.5f),modifier=Modifier.size(48.dp))
                Text(if(!permitted) "Camera permission required" else if(source==null) "No cameras found" else "No supported stream",color=Color.White)
                if(!permitted) Button(onClick={permission.launch(Manifest.permission.CAMERA)}){Text("Allow camera")}
                else TextButton(onClick={sourceList=catalog.discover();panel="camera"}){Text("Choose camera")}
            }
        }
        if(grid) Canvas(Modifier.fillMaxSize()) {
            for(i in 1..2) {
                drawLine(Color.White.copy(alpha=.32f),Offset(size.width*i/3,0f),Offset(size.width*i/3,size.height))
                drawLine(Color.White.copy(alpha=.32f),Offset(0f,size.height*i/3),Offset(size.width,size.height*i/3))
            }
        }
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).safeDrawingPadding().padding(14.dp),
            horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
            OverlayButton(Icons.Default.Cameraswitch,"Camera source",!busy&&!recording){panel="camera"}
            Surface(color=Color.Black.copy(alpha=.52f),shape=RoundedCornerShape(24.dp)) {
                Row(Modifier.clickable(enabled=!busy&&!recording){panel="capture"}.padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(option?.let { if(mode==CaptureMode.VIDEO || source?.usb!=null) "${it.height}p · ${it.fps}" else "${(it.width.toLong()*it.height/1_000_000)} MP" } ?: "Options",color=Color.White)
                    Icon(Icons.Default.ExpandMore,"Capture options",tint=Color.White)
                }
            }
            OverlayButton(Icons.Default.Settings,"Settings",!busy&&!recording,openSettings)
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal=14.dp,vertical=12.dp),
            horizontalAlignment=Alignment.CenterHorizontally) {
            if(status.isNotBlank()) Surface(color=Color.Black.copy(.55f),shape=RoundedCornerShape(14.dp)){
                Text(status,modifier=Modifier.padding(horizontal=12.dp,vertical=6.dp),color=Color.White,style=MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.background(Color.Black.copy(.48f),RoundedCornerShape(30.dp)).padding(4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                CaptureMode.entries.forEach { m -> Surface(shape=RoundedCornerShape(25.dp),color=if(mode==m) MaterialTheme.colorScheme.primary else Color.Transparent,
                    modifier=Modifier.clickable(enabled=!busy&&!recording){mode=m}) {
                    Text(m.label,color=if(mode==m) MaterialTheme.colorScheme.onPrimary else Color.White,modifier=Modifier.padding(horizontal=18.dp,vertical=10.dp))
                }}
            }
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                OverlayButton(Icons.Default.PhotoLibrary,"Galleries",!busy&&!recording){openGallery(false)}
                Box(Modifier.size(83.dp).border(3.dp,Color.White,CircleShape).padding(7.dp).clip(CircleShape)
                    .background(if(mode==CaptureMode.VIDEO) Color(0xFFE65C56) else Color.White.copy(alpha=if(ready) 1f else .4f))
                    .clickable(enabled=ready&&!busy){
                        if(mode==CaptureMode.VIDEO && !recording && audio && ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                            micPermission.launch(Manifest.permission.RECORD_AUDIO)
                        else engine?.shutter(audio && ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)
                    },contentAlignment=Alignment.Center) {
                    if(recording) Box(Modifier.size(26.dp).background(Color.White,RoundedCornerShape(5.dp)))
                    else if(busy) CircularProgressIndicator(Modifier.size(32.dp),color=Color.DarkGray)
                    else if(mode==CaptureMode.NIGHT) Icon(Icons.Default.NightlightRound,"Capture night photo",tint=Color.Black)
                }
                OverlayButton(Icons.Default.SdCard,"Import SD card",!busy&&!recording){openGallery(true)}
            }
        }
    }
    if(panel!=null) ModalBottomSheet(onDismissRequest={panel=null}) {
        Column(Modifier.fillMaxWidth().padding(horizontal=20.dp).navigationBarsPadding()) {
            Text(if(panel=="camera") "Camera source" else "Capture options",style=MaterialTheme.typography.headlineSmall)
            if(panel=="camera") {
                TextButton(onClick={sourceList=catalog.discover()}){Icon(Icons.Default.Refresh,null);Text("Refresh cameras")}
                LazyColumn(Modifier.heightIn(max=420.dp)) {items(sourceList,key={it.id}) { cam ->
                    ListItem(headlineContent={Text(cam.label)},supportingContent={Text(if(cam.usb!=null) "USB/UVC • manual stream selection" else if(cam.physicalId!=null) "Direct physical lens" else "Android Camera2")},
                        leadingContent={RadioButton(selected=cam.id==source?.id,onClick=null)},
                        modifier=Modifier.clickable {sourceId=cam.id;prefs.edit().putString("cameraId",cam.id).apply();restart++;panel=null})
                }}
            } else {
                if(mode==CaptureMode.NIGHT) Text(if(source?.usb==null && source!=null && catalog.extension(source)) "Uses the device's night extension." else "Four-frame noise reduction. Keep the camera still.",style=MaterialTheme.typography.bodySmall)
                Row(verticalAlignment=Alignment.CenterVertically){Text("Composition grid",Modifier.weight(1f));Switch(grid,{grid=it;prefs.edit().putBoolean("grid",it).apply()})}
                if(mode==CaptureMode.VIDEO) Row(verticalAlignment=Alignment.CenterVertically){Text("Record microphone audio",Modifier.weight(1f));Switch(audio,{audio=it;prefs.edit().putBoolean("audio",it).apply()})}
                Text("Stream / capture resolution",style=MaterialTheme.typography.titleMedium)
                LazyColumn(Modifier.heightIn(max=350.dp)) {items(options) { opt ->
                    ListItem(headlineContent={Text(opt.label)},supportingContent=if(opt.range!=null && opt.range.lower!=opt.range.upper) {{Text("AE range ${opt.range.lower}–${opt.range.upper} fps")}} else null,
                        leadingContent={RadioButton(opt==option,onClick=null)},
                        modifier=Modifier.clickable {
                            if(source?.usb!=null){usbRequested=opt;restart++}else phoneSelected=opt
                            panel=null
                        })
                }}
                if(options.isEmpty()) Text("Options become available after the camera opens.")
                TextButton(onClick={restart++;panel=null}){Text("Reopen camera")}
            }
            Spacer(Modifier.height(18.dp))
        }
    }
}
@Composable fun OverlayButton(icon:ImageVector,label:String,enabled:Boolean=true,action:()->Unit) {
    IconButton(onClick=action,enabled=enabled,modifier=Modifier.size(52.dp).background(Color.Black.copy(alpha=.48f),CircleShape)) {
        Icon(icon,label,tint=Color.White.copy(alpha=if(enabled)1f else .35f),modifier=Modifier.size(25.dp))
    }
}
