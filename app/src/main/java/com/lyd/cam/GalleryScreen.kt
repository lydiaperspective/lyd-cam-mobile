package com.lyd.cam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.view.WindowManager
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

private data class AlbumSummary(val album:Album,val count:Int,val recent:List<Asset>)
private fun thumb(file:File,kind:FileKind,limit:Int):Bitmap? = runCatching {
    if(kind==FileKind.VIDEO) {
        val retriever=MediaMetadataRetriever()
        try {retriever.setDataSource(file.path);retriever.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,limit,limit)}
        finally {retriever.release()}
    } else {
        val exif=runCatching{ExifInterface(file)}.getOrNull()
        val embedded=if(kind==FileKind.RAW) exif?.thumbnail else null
        val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
        if(embedded!=null) BitmapFactory.decodeByteArray(embedded,0,embedded.size,bounds) else BitmapFactory.decodeFile(file.path,bounds)
        var sample=1
        while(maxOf(bounds.outWidth,bounds.outHeight)/sample>limit*2) sample*=2
        val opts=BitmapFactory.Options().apply{inSampleSize=sample}
        val b=if(embedded!=null) BitmapFactory.decodeByteArray(embedded,0,embedded.size,opts) else BitmapFactory.decodeFile(file.path,opts)
        if(b==null) null else {
            val orientation=exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION,1) ?: 1
            val matrix=Matrix().apply {
                when(orientation) {
                    2->setScale(-1f,1f);3->setRotate(180f);4->setScale(1f,-1f)
                    5->{setRotate(90f);postScale(-1f,1f)};6->setRotate(90f)
                    7->{setRotate(270f);postScale(-1f,1f)};8->setRotate(270f)
                }
            }
            if(matrix.isIdentity)b else Bitmap.createBitmap(b,0,0,b.width,b.height,matrix,true).also{if(it!==b)b.recycle()}
        }
    }
}.getOrNull()

@Composable private fun AssetImage(store:GalleryStore,asset:Asset,modifier:Modifier,large:Boolean=false) {
    val bitmap by produceState<Bitmap?>(null,asset.id,asset.path,large) {
        value=withContext(Dispatchers.IO){thumb(store.file(asset),asset.kind,if(large)1800 else 320)}
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant),contentAlignment=Alignment.Center) {
        val b=bitmap
        if(b!=null) Image(b.asImageBitmap(),asset.name,Modifier.fillMaxSize(),contentScale=if(large)ContentScale.Fit else ContentScale.Crop)
        else Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Icon(if(asset.kind==FileKind.VIDEO)Icons.Default.Videocam else Icons.Default.Image,null)
            Text(asset.name.substringAfterLast('.').uppercase(),style=MaterialTheme.typography.labelSmall)
        }
    }
}
@OptIn(ExperimentalMaterial3Api::class,ExperimentalFoundationApi::class)
@Composable fun GalleryScreen(activity:MainActivity,store:GalleryStore,startImport:Boolean,back:()->Unit) {
    val scope=rememberCoroutineScope()
    val snack=remember{SnackbarHostState()}
    var version by remember{mutableIntStateOf(0)}
    val albums=remember(version){store.albums()}
    var currentId by remember{mutableStateOf<String?>(null)}
    val current=albums.firstOrNull{it.id==currentId}
    var viewer by remember{mutableStateOf<Asset?>(null)}
    var importView by remember{mutableStateOf(startImport)}
    var galleryFilter by remember{mutableStateOf<AlbumKind?>(null)}
    var fileFilter by remember{mutableStateOf<FileKind?>(null)}
    var selected by remember{mutableStateOf(setOf<String>())}
    var dialog by remember{mutableStateOf<String?>(null)}
    var unlockTarget by remember{mutableStateOf<Album?>(null)}
    var unlockAction by remember{mutableStateOf<(() -> Unit)?>(null)}
    var password by remember{mutableStateOf("")}
    var error by remember{mutableStateOf("")}
    var working by remember{mutableStateOf(false)}
    // Monotonic session-only authorization; never persisted across process restarts.
    val unlocked=remember{mutableStateMapOf<String,Long>()}
    fun allowed(a:Album)=a.lock==LockKind.NONE || (unlocked[a.id] ?: 0)>SystemClock.elapsedRealtime()
    fun authorize(a:Album) {
        unlocked[a.id]=if(a.minutes==0) Long.MAX_VALUE else SystemClock.elapsedRealtime()+a.minutes*60_000L
    }
    fun notify(text:String){scope.launch{snack.showSnackbar(text)}}
    fun requireAccess(a:Album,action:()->Unit) {
        if(allowed(a)) {action();return}
        if(a.lock==LockKind.DEVICE) {
            val auth=BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            if(BiometricManager.from(activity).canAuthenticate(auth)!=BiometricManager.BIOMETRIC_SUCCESS) {notify("Set up a device PIN or biometric first.");return}
            BiometricPrompt(activity,ContextCompat.getMainExecutor(activity),object:BiometricPrompt.AuthenticationCallback(){
                override fun onAuthenticationSucceeded(result:BiometricPrompt.AuthenticationResult){authorize(a);action()}
                override fun onAuthenticationError(code:Int,message:CharSequence){notify(message.toString())}
            }).authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Unlock ${a.title}").setAllowedAuthenticators(auth).build())
        } else {unlockTarget=a;unlockAction=action;password="";error=""}
    }
    fun closeAlbum() {
        current?.let{if(it.minutes==0) unlocked.remove(it.id)}
        viewer=null;currentId=null;selected=emptySet()
    }
    val started=Started()
    LaunchedEffect(started){if(!started && current?.lock!=LockKind.NONE && current?.minutes==0)closeAlbum()}
    LaunchedEffect(currentId) {
        while(currentId!=null) {
            delay(500)
            val a=current
            if(a!=null && !allowed(a)) {closeAlbum();notify("Gallery locked");break}
        }
    }
    DisposableEffect(current?.lock) {
        if(current?.lock!=null && current.lock!=LockKind.NONE) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    val allAssets=remember(version,currentId){currentId?.let(store::assets).orEmpty()}
    LaunchedEffect(importView) {
        if(!importView) albums.filter{it.minutes==0&&it.id!=currentId}.forEach{unlocked.remove(it.id)}
    }
    fun navigateBack(){
        if(working)return
        when {
            viewer!=null->viewer=null
            selected.isNotEmpty()->selected=emptySet()
            importView->importView=false
            currentId!=null->closeAlbum()
            else->back()
        }
    }
    BackHandler(onBack=::navigateBack)
    if(importView) {
        ImportScreen(activity,store,albums,allowedAlbums=albums.filter(::allowed).map{it.id}.toSet(),onUnlock={a->requireAccess(a){version++}},
            onBusy={working=it},onDone={version++;importView=false},back={if(!working)importView=false})
    } else Scaffold(snackbarHost={SnackbarHost(snack)},topBar={
        TopAppBar(title={Text(if(viewer!=null)viewer!!.name else if(selected.isNotEmpty())"${selected.size} selected" else current?.title ?: "Galleries",maxLines=1,overflow=TextOverflow.Ellipsis)},
            navigationIcon={IconButton(::navigateBack){Icon(Icons.Default.ArrowBack,"Back")}},
            actions={
                if(viewer==null && currentId==null) {
                    IconButton({dialog="create"}){Icon(Icons.Default.CreateNewFolder,"New gallery")}
                    IconButton({importView=true}){Icon(Icons.Default.SdCard,"Import SD card")}
                } else if(viewer==null && current!=null && selected.isEmpty() && allowed(current)) {
                    IconButton({dialog="rename"}){Icon(Icons.Default.Edit,"Rename gallery")}
                    IconButton({dialog="lock"}){Icon(if(current.lock==LockKind.NONE)Icons.Default.LockOpen else Icons.Default.Lock,"Gallery lock")}
                    IconButton({dialog="deleteAlbum"}){Icon(Icons.Default.Delete,"Delete gallery")}
                } else if(selected.isNotEmpty()) {
                    IconButton({dialog="move"}){Icon(Icons.Default.DriveFileMove,"Move selected")}
                    IconButton({dialog="deleteAssets"}){Icon(Icons.Default.Delete,"Delete selected")}
                }
            })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal=14.dp)) {
            if(viewer!=null && current!=null && allowed(current)) {
                val asset=viewer!!
                if(asset.kind==FileKind.VIDEO) AndroidView(factory={c-> VideoView(c).apply{
                    setVideoPath(store.file(asset).path);setMediaController(MediaController(c).also{it.setAnchorView(this)});setOnPreparedListener{start()}
                }},modifier=Modifier.fillMaxWidth().weight(1f))
                else AssetImage(store,asset,Modifier.fillMaxWidth().weight(1f),true)
                Text(asset.name,style=MaterialTheme.typography.titleMedium)
                Text("${asset.kind} · ${GalleryRules.dateOf(asset.date)} · ${store.file(asset).length()/1024} KiB")
                if(asset.kind==FileKind.RAW) Text("Embedded preview, when available. The original RAW file is retained unchanged.",style=MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick={selected=setOf(asset.id);viewer=null;dialog="move"}){Text("Move")}
                    TextButton(onClick={selected=setOf(asset.id);viewer=null;dialog="deleteAssets"}){Text("Delete")}
                }
            } else if(current==null) {
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilterChip(galleryFilter==null,{galleryFilter=null},{Text("All galleries")})
                    FilterChip(galleryFilter==AlbumKind.RAW,{galleryFilter=AlbumKind.RAW},{Text("RAW")})
                    FilterChip(galleryFilter==AlbumKind.STANDARD,{galleryFilter=AlbumKind.STANDARD},{Text("JPEG / PNG")})
                }
                FileFilters(fileFilter){fileFilter=it}
                val summaries=remember(version,galleryFilter,fileFilter) {
                    albums.filter{galleryFilter==null||it.kind==galleryFilter}.map { a ->
                        val assets=if(a.lock==LockKind.NONE)store.assets(a.id) else emptyList()
                        val items=assets.filter{fileFilter==null||it.kind==fileFilter}
                        AlbumSummary(a,items.size,items.take(3))
                    }.filter{fileFilter==null||it.count>0||it.album.lock!=LockKind.NONE}
                }
                LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(vertical=12.dp)) {
                    items(summaries,key={it.album.id}) { s ->
                        Card(Modifier.fillMaxWidth().clickable{requireAccess(s.album){currentId=s.album.id;selected=emptySet()}},shape=RoundedCornerShape(18.dp)) {
                            Column(Modifier.padding(12.dp)) {
                                Row(verticalAlignment=Alignment.CenterVertically) {
                                    Icon(if(s.album.lock==LockKind.NONE)Icons.Default.Folder else Icons.Default.Lock,null,tint=MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(8.dp));Text(s.album.title,Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                                    Text(if(s.album.kind==AlbumKind.RAW)"RAW" else "Photos",style=MaterialTheme.typography.labelMedium)
                                }
                                Spacer(Modifier.height(8.dp))
                                if(s.album.lock!=LockKind.NONE) Text("Locked gallery",style=MaterialTheme.typography.bodySmall)
                                else if(s.recent.isEmpty()) Text("Empty gallery",style=MaterialTheme.typography.bodySmall)
                                else Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    s.recent.forEach{AssetImage(store,it,Modifier.weight(1f).height(105.dp).clip(RoundedCornerShape(8.dp)))}
                                    repeat(3-s.recent.size){Spacer(Modifier.weight(1f))}
                                }
                                if(s.album.lock==LockKind.NONE)Text("${s.count} files",style=MaterialTheme.typography.labelMedium,modifier=Modifier.padding(top=7.dp))
                            }
                        }
                    }
                    if(summaries.isEmpty()) item{Text("No matching galleries",Modifier.padding(24.dp))}
                }
            } else if(allowed(current)) {
                FileFilters(fileFilter){fileFilter=it}
                val list=allAssets.filter{fileFilter==null||it.kind==fileFilter}
                if(list.isEmpty()) Text("No files in this gallery",Modifier.padding(24.dp))
                LazyVerticalGrid(GridCells.Adaptive(112.dp),verticalArrangement=Arrangement.spacedBy(8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(vertical=12.dp)) {
                    items(list,key={it.id}) { asset ->
                        val checked=asset.id in selected
                        Column(Modifier.clip(RoundedCornerShape(10.dp)).background(if(checked)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                            .combinedClickable(onClick={if(selected.isEmpty()) viewer=asset else selected=if(checked)selected-asset.id else selected+asset.id},
                                onLongClick={selected=if(checked)selected-asset.id else selected+asset.id})) {
                            Box {
                                AssetImage(store,asset,Modifier.fillMaxWidth().aspectRatio(1f))
                                if(checked) Icon(Icons.Default.CheckCircle,"Selected",tint=MaterialTheme.colorScheme.primary,modifier=Modifier.align(Alignment.TopEnd).padding(5.dp))
                            }
                            Text(asset.name,modifier=Modifier.padding(5.dp),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
    if(unlockTarget!=null) AlertDialog(onDismissRequest={unlockTarget=null;unlockAction=null},title={Text("Unlock ${unlockTarget!!.title}")},
        text={Column{OutlinedTextField(password,{password=it},label={Text("Password / PIN")},visualTransformation=PasswordVisualTransformation(),singleLine=true);if(error.isNotBlank())Text(error,color=MaterialTheme.colorScheme.error)}},
        confirmButton={TextButton(onClick={
            val a=unlockTarget ?: return@TextButton
            scope.launch {
                if(withContext(Dispatchers.Default){GalleryRules.matches(password,a.secret)}){authorize(a);unlockTarget=null;password="";unlockAction?.invoke();unlockAction=null}
                else error="Incorrect password or PIN"
            }
        }){Text("Unlock")}},dismissButton={TextButton({unlockTarget=null;unlockAction=null}){Text("Cancel")}})
    if(dialog=="create"||dialog=="rename") {
        var title by remember(dialog){mutableStateOf(if(dialog=="rename")current?.title.orEmpty() else "")}
        var kind by remember{mutableStateOf(AlbumKind.STANDARD)}
        AlertDialog(onDismissRequest={dialog=null},title={Text(if(dialog=="create")"New gallery" else "Rename gallery")},
            text={Column{OutlinedTextField(title,{title=it},label={Text("Gallery name")},singleLine=true)
                if(dialog=="create") Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){AlbumKind.entries.forEach{ k->FilterChip(kind==k,{kind=k},{Text(if(k==AlbumKind.RAW)"RAW" else "Photos")})}}
            }},confirmButton={TextButton(enabled=title.isNotBlank(),onClick={
                runCatching {if(dialog=="create")store.create(title,kind) else current?.let{store.rename(it.id,title)}}.onFailure{notify(it.message ?: "Operation failed")}
                version++;dialog=null
            }){Text("Save")}},dismissButton={TextButton({dialog=null}){Text("Cancel")}})
    }
    if(dialog=="deleteAlbum"||dialog=="deleteAssets") {
        AlertDialog(onDismissRequest={dialog=null},title={Text(if(dialog=="deleteAlbum")"Delete gallery?" else "Delete selected files?")},
            text={Text("This permanently removes the originals from the app library. This cannot be undone.")},
            confirmButton={TextButton(onClick={
                val type=dialog;dialog=null;working=true
                scope.launch {
                    val outcome=withContext(Dispatchers.IO){runCatching{
                        if(type=="deleteAlbum")store.deleteAlbum(requireNotNull(currentId)) else allAssets.filter{it.id in selected}.forEach(store::deleteAsset)
                    }}
                    working=false;outcome.onFailure{notify(it.message ?: "Delete failed")}
                    if(type=="deleteAlbum") closeAlbum();selected=emptySet();version++
                }
            }){Text("Delete",color=MaterialTheme.colorScheme.error)}},dismissButton={TextButton({dialog=null}){Text("Cancel")}})
    }
    if(dialog=="move") AlertDialog(onDismissRequest={dialog=null},title={Text("Move to gallery")},text={
        LazyColumn(Modifier.heightIn(max=320.dp)){
            items(albums.filter{it.id!=currentId}){ dest->
                ListItem(headlineContent={Text(dest.title)},supportingContent=if(dest.lock!=LockKind.NONE){{Text("Authentication required")}} else null,modifier=Modifier.clickable{
                    dialog=null
                    requireAccess(dest){
                        if(current==null || !allowed(current)) {notify("Source gallery locked");return@requireAccess}
                        working=true
                        scope.launch {
                            val result=withContext(Dispatchers.IO){runCatching{allAssets.filter{it.id in selected}.forEach{store.move(it,dest)}}}
                            if(dest.minutes==0) unlocked.remove(dest.id)
                            working=false;selected=emptySet();version++;result.onFailure{notify(it.message ?: "Move failed")}
                        }
                    }
                })
            }
        }
    },confirmButton={TextButton({dialog=null}){Text("Cancel")}})
    if(dialog=="lock" && current!=null) {
        var lock by remember{mutableStateOf(current.lock)}
        var code by remember{mutableStateOf("")}
        var minutes by remember{mutableStateOf(current.minutes.toString())}
        var lockError by remember{mutableStateOf("")}
        AlertDialog(onDismissRequest={dialog=null},title={Text("Gallery lock")},text={Column{
            listOf(LockKind.NONE to "No lock",LockKind.DEVICE to "Device biometrics / PIN",LockKind.PASSWORD to "Gallery password / PIN").forEach{(k,label)->
                Row(Modifier.fillMaxWidth().clickable{lock=k},verticalAlignment=Alignment.CenterVertically){RadioButton(lock==k,{lock=k});Text(label)}
            }
            if(lock==LockKind.PASSWORD)OutlinedTextField(code,{code=it},label={Text("New password or PIN (6+ characters)")},visualTransformation=PasswordVisualTransformation(),singleLine=true)
            if(lock!=LockKind.NONE) {
                OutlinedTextField(minutes,{minutes=it.filter(Char::isDigit).take(4)},label={Text("Relock minutes (0 = on close)")},singleLine=true)
                Text("Timed locks expire after unlocking. All locks reset when the app restarts.",style=MaterialTheme.typography.bodySmall)
            }
            if(lockError.isNotBlank())Text(lockError,color=MaterialTheme.colorScheme.error)
        }},confirmButton={TextButton(onClick={
            val n=if(lock==LockKind.NONE)0 else minutes.toIntOrNull()
            val auth=BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            if(n==null||n !in 0..1440){lockError="Enter 0–1440 minutes";return@TextButton}
            if(lock==LockKind.PASSWORD&&code.length<6){lockError="Use at least 6 characters";return@TextButton}
            if(lock==LockKind.DEVICE&&BiometricManager.from(activity).canAuthenticate(auth)!=BiometricManager.BIOMETRIC_SUCCESS){lockError="Set up a screen lock or biometrics first";return@TextButton}
            val id=current.id
            scope.launch {
                val result=withContext(Dispatchers.IO){runCatching{store.setLock(id,lock,code,n)}}
                result.onSuccess{unlocked.remove(id);closeAlbum();dialog=null;version++}.onFailure{lockError=it.message ?: "Lock failed"}
            }
        }){Text("Save")}},dismissButton={TextButton({dialog=null}){Text("Cancel")}})
    }
    if(working&&!importView) AlertDialog(onDismissRequest={},confirmButton={},title={Text("Working…")},text={LinearProgressIndicator(Modifier.fillMaxWidth())})
}

@Composable private fun FileFilters(filter:FileKind?,change:(FileKind?)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        FilterChip(filter==null,{change(null)},{Text("All")})
        FileKind.entries.forEach{k->FilterChip(filter==k,{change(k)},{Text(when(k){FileKind.RAW->"RAW";FileKind.PHOTO->"Images";FileKind.VIDEO->"Videos"})})}
    }
}
