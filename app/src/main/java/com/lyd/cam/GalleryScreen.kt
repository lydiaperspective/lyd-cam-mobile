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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate

private data class GalleryViewerSelection(val id:String,val video:Boolean)
private data class AlbumSummary(val album:Album,val count:Int,val recent:List<Asset>,val storage:StorageSummary?)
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
        val sample=PhotoViewerMath.sampleSize(bounds.outWidth,bounds.outHeight,limit*2)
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

@Composable private fun AssetImage(
    store:GalleryStore,asset:Asset,modifier:Modifier,large:Boolean=false,
    zoomActive:Boolean=false,onPagerLock:(Boolean)->Unit={}
) {
    val context=LocalContext.current.applicationContext
    val local=store.file(asset).isFile
    val link=if(local)null else store.remoteAsset(asset.id)
    var retry by remember(asset.id){mutableIntStateOf(0)}
    var bitmap by remember(asset.id,asset.path,large,local,link?.remoteId,retry){mutableStateOf<Bitmap?>(null)}
    LaunchedEffect(asset.id,asset.path,large,local,link?.remoteId,retry){
        bitmap=withContext(Dispatchers.IO){runCatching{
            if(local)thumb(store.file(asset),asset.kind,if(large)2048 else 320)
            else link?.let{RemoteMediaCache.bitmap(context,it,large)}
        }.getOrNull()}
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant),contentAlignment=Alignment.Center) {
        val b=bitmap
        if(b!=null){
            if(large&&asset.kind!=FileKind.VIDEO)ZoomableGalleryImage(b,asset.name,zoomActive,onPagerLock)
            else Image(b.asImageBitmap(),asset.name,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        }
        else Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Icon(if(!local)Icons.Default.CloudOff else if(asset.kind==FileKind.VIDEO)Icons.Default.Videocam else Icons.Default.Image,null)
            Text(asset.name.substringAfterLast('.').uppercase(),style=MaterialTheme.typography.labelSmall)
            if(large&&!local&&link!=null)TextButton({retry++}){Text("Retry preview")}
        }
        if(!local&&link!=null)Icon(Icons.Default.Cloud,"Remote original",Modifier.align(Alignment.BottomEnd).padding(6.dp),tint=MaterialTheme.colorScheme.primary)
    }
}
@Composable private fun GalleryPhotoPager(store:GalleryStore,photos:List<Asset>,pager:PagerState,modifier:Modifier){
    var lockedPageId by remember{mutableStateOf<String?>(null)}
    val activeId=photos.getOrNull(pager.currentPage)?.id
    HorizontalPager(state=pager,modifier=modifier,key={photos[it].id},beyondViewportPageCount=0,
        userScrollEnabled=lockedPageId==null||lockedPageId!=activeId){page->
        val asset=photos[page]
        AssetImage(store,asset,Modifier.fillMaxSize(),large=true,zoomActive=page==pager.currentPage,
            onPagerLock={locked->
                if(locked)lockedPageId=asset.id
                else if(lockedPageId==asset.id)lockedPageId=null
            })
    }
}
@Composable private fun GalleryVideo(store:GalleryStore,asset:Asset,modifier:Modifier){
    val context=LocalContext.current.applicationContext
    val local=store.file(asset)
    var file by remember(asset.id){mutableStateOf<File?>(local.takeIf{it.isFile})}
    var error by remember(asset.id){mutableStateOf("")}
    var retry by remember(asset.id){mutableIntStateOf(0)}
    LaunchedEffect(asset.id,retry){
        if(local.isFile){file=local;return@LaunchedEffect}
        var temporary:File?=null
        try{
            error=""
            withContext(Dispatchers.IO){
                temporary=RemoteMediaCache.video(context,asset,requireNotNull(store.remoteAsset(asset.id)){"No remote original recorded"})
            }
            file=temporary;awaitCancellation()
        }catch(e:CancellationException){throw e}
        catch(e:Exception){error=e.message?:"Could not load remote video"}
        finally{temporary?.delete()}
    }
    val current=file
    if(current!=null)key(current.path){
        AndroidView(factory={c->VideoView(c).apply{
            setVideoPath(current.path);setMediaController(MediaController(c).also{it.setAnchorView(this)});setOnPreparedListener{start()}
        }},modifier=modifier,onReset=null,onRelease={it.stopPlayback()})
    } else Box(modifier,contentAlignment=Alignment.Center){
        Column(horizontalAlignment=Alignment.CenterHorizontally){
            if(error.isBlank()){CircularProgressIndicator();Text("Downloading remote video…")}
            else{Text(error);TextButton({retry++}){Text("Retry")}}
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
    var viewing by remember{mutableStateOf<GalleryViewerSelection?>(null)}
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
    var remoteProgress by remember{mutableStateOf<Triple<Int,Int,String>?>(null)}
    var remoteResult by remember{mutableStateOf<String?>(null)}
    val connection=remember{RemoteConnectionStore(activity.applicationContext).connection()}
    LaunchedEffect(Unit){
        var token=withContext(Dispatchers.IO){store.storageToken()}
        while(true){delay(3000);val next=withContext(Dispatchers.IO){store.storageToken()};if(next!=token){token=next;version++}}
    }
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
        viewing=null;currentId=null;selected=emptySet();dialog=null;remoteResult=null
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
    val visibleAssets=remember(allAssets,fileFilter){allAssets.filter{fileFilter==null||it.kind==fileFilter}}
    val photos=remember(allAssets,fileFilter){PhotoViewerMath.photos(allAssets,fileFilter)}
    val photoSelection=viewing?.takeIf{!it.video&&current!=null&&allowed(current)&&photos.isNotEmpty()}
    val photoPager=if(photoSelection!=null)key(currentId){
        rememberPagerState(initialPage=PhotoViewerMath.initialPage(photos,photoSelection.id)){photos.size}
    }else null
    // A stable asset ID keys each page; use the current pager page for the
    // title, details and management actions instead of the initially tapped file.
    val viewer=if(current!=null&&allowed(current)){
        if(photoPager!=null)photos.getOrNull(photoPager.currentPage.coerceIn(0,photos.lastIndex))
        else viewing?.takeIf{it.video}?.let{v->visibleAssets.firstOrNull{it.id==v.id}}
    }else null
    LaunchedEffect(viewing,viewer==null){if(viewing!=null&&viewer==null)viewing=null}
    LaunchedEffect(importView) {
        if(!importView) albums.filter{it.minutes==0&&it.id!=currentId}.forEach{unlocked.remove(it.id)}
    }
    fun remoteOperation(action:String){
        val a=current?:return
        if(!allowed(a))return
        dialog=null;working=true;remoteProgress=Triple(0,0,"Preparing…")
        val authorizedLocked=a.lock!=LockKind.NONE
        scope.launch{
            val result=withContext(Dispatchers.IO){runCatching{
                val progress:(Int,Int,String)->Unit={done,total,name->
                    scope.launch{remoteProgress=Triple(done,total,name)}
                }
                when(action){
                    "offload"->RemoteSync.offload(activity.applicationContext,store,a.id,authorizedLocked,progress)
                    "restore"->RemoteSync.restore(activity.applicationContext,store,a.id,progress)
                    else->RemoteSync.backup(activity.applicationContext,store,a.id,allowLocked=authorizedLocked,progress=progress)
                }
            }}
            working=false;remoteProgress=null;version++
            val label=when(action){"offload"->"Space freed";"restore"->"Restored";else->"Backup"}
            val details=result.fold({r->r.message(label)+(if(r.failures.isNotEmpty())"\n\n"+r.failures.take(10).joinToString("\n") else "")},{it.message?:"Operation failed"})
            if(currentId==a.id&&allowed(a))remoteResult=details else notify("Storage operation finished")
        }
    }
    fun navigateBack(){
        if(working)return
        when {
            viewing!=null->viewing=null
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
        TopAppBar(title={Text(if(viewer!=null)viewer.name else if(selected.isNotEmpty())"${selected.size} selected" else current?.title ?: "Galleries",maxLines=1,overflow=TextOverflow.Ellipsis)},
            navigationIcon={IconButton(::navigateBack){Icon(Icons.Default.ArrowBack,"Back")}},
            actions={
                if(viewer==null && currentId==null) {
                    IconButton({dialog="create"}){Icon(Icons.Default.CreateNewFolder,"New gallery")}
                    IconButton({importView=true}){Icon(Icons.Default.SdCard,"Import SD card")}
                } else if(viewer==null && current!=null && selected.isEmpty() && allowed(current)) {
                    if(connection!=null)IconButton({dialog="storage"}){Icon(Icons.Default.Cloud,"Immich storage")}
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
                val asset=viewer
                val navigating=photoPager?.isScrollInProgress==true
                if(photoPager!=null){
                    GalleryPhotoPager(store,photos,photoPager,Modifier.fillMaxWidth().weight(1f))
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){
                        IconButton(enabled=!navigating&&photoPager.currentPage>0,onClick={
                            scope.launch{photoPager.animateScrollToPage((photoPager.currentPage-1).coerceAtLeast(0))}
                        }){Icon(Icons.Default.ChevronLeft,"Previous photo")}
                        Text("${photoPager.currentPage+1} / ${photos.size}",style=MaterialTheme.typography.labelMedium)
                        IconButton(enabled=!navigating&&photoPager.currentPage<photos.lastIndex,onClick={
                            scope.launch{photoPager.animateScrollToPage((photoPager.currentPage+1).coerceAtMost(photos.lastIndex))}
                        }){Icon(Icons.Default.ChevronRight,"Next photo")}
                    }
                }else GalleryVideo(store,asset,Modifier.fillMaxWidth().weight(1f))
                val original=store.file(asset)
                val link=store.remoteAsset(asset.id)
                Text("${asset.kind} · ${GalleryRules.dateOf(asset.date)} · ${formatBytes(if(original.isFile)original.length() else link?.bytes?:0)}")
                if(!original.isFile&&link!=null)Text("Immich original · use gallery storage to restore offline access",style=MaterialTheme.typography.bodySmall)
                if(asset.kind==FileKind.RAW) Text("Embedded preview, when available. The original RAW file is retained unchanged.",style=MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled=!navigating,onClick={selected=setOf(asset.id);viewing=null;dialog="move"}){Text("Move")}
                    TextButton(enabled=!navigating,onClick={selected=setOf(asset.id);viewing=null;dialog="deleteAssets"}){Text("Delete")}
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
                        AlbumSummary(a,items.size,items.take(3),if(a.lock==LockKind.NONE)store.storageSummary(a.id) else null)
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
                                if(s.album.lock==LockKind.NONE)Text("${s.count} files · ${s.storage?.label ?: "Local only"}",style=MaterialTheme.typography.labelMedium,modifier=Modifier.padding(top=7.dp))
                            }
                        }
                    }
                    if(summaries.isEmpty()) item{Text("No matching galleries",Modifier.padding(24.dp))}
                }
            } else if(allowed(current)) {
                if(connection!=null){
                    val storage=remember(version,currentId){store.storageSummary(current.id)}
                    ListItem(headlineContent={Text(storage.label)},supportingContent={Text("${formatBytes(storage.localBytes)} local · ${storage.backed} backed up")},
                        leadingContent={Icon(Icons.Default.Cloud,null)},modifier=Modifier.clickable{dialog="storage"})
                }
                FileFilters(fileFilter){fileFilter=it}
                val list=visibleAssets
                if(list.isEmpty()) Text("No files in this gallery",Modifier.padding(24.dp))
                LazyVerticalGrid(GridCells.Adaptive(112.dp),verticalArrangement=Arrangement.spacedBy(8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(vertical=12.dp)) {
                    items(list,key={it.id}) { asset ->
                        val checked=asset.id in selected
                        Column(Modifier.clip(RoundedCornerShape(10.dp)).background(if(checked)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                            .combinedClickable(onClick={if(selected.isEmpty()) viewing=GalleryViewerSelection(asset.id,asset.kind==FileKind.VIDEO) else selected=if(checked)selected-asset.id else selected+asset.id},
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
            text={Text("This permanently removes the selected originals and catalog entries from the app library. Any backed-up originals and albums remain on Immich. This cannot be undone in LYD Cam.")},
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
                Text("Timed locks expire after unlocking. All locks reset when the app restarts. Locking disables automatic backup. Existing Immich copies are not protected by this lock.",style=MaterialTheme.typography.bodySmall)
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
    if(dialog=="storage"&&current!=null&&allowed(current)&&connection!=null){
        val summary=remember(version,currentId){store.storageSummary(current.id)}
        val mapping=remember(version,currentId){store.remoteAlbum(current.id)}
        AlertDialog(onDismissRequest={dialog=null},title={Text("Immich storage")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(summary.label,style=MaterialTheme.typography.titleMedium)
                Text("${summary.local} local · ${summary.backed} backed up · ${summary.remoteOnly} remote-only")
                Text("${formatBytes(summary.localBytes)} on device")
                if(summary.missing>0)Text("${summary.missing} originals missing",color=MaterialTheme.colorScheme.error)
                if(mapping?.lastError?.isNotBlank()==true)Text(mapping.lastError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                if(mapping!=null&&mapping.lastSync>0)Text("Last backup attempt: "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(mapping.lastSync)),style=MaterialTheme.typography.bodySmall)
                Row(verticalAlignment=Alignment.CenterVertically){
                    Column(Modifier.weight(1f)){Text("Automatic backup");Text(if(current.lock!=LockKind.NONE)"Unavailable for locked galleries" else if(!connection.enabled)"Background backup paused in Settings" else "Keep new files backed up",style=MaterialTheme.typography.bodySmall)}
                    Switch(mapping?.automatic==true,{enabled->
                        runCatching{store.automaticBackup(current.id,connection,enabled);if(enabled)BackupScheduler.kick(activity.applicationContext)}
                            .onFailure{notify(it.message?:"Could not update backup")};version++
                    },enabled=current.lock==LockKind.NONE)
                }
                if(current.lock!=LockKind.NONE)Text("Manual backup uploads originals outside the app's gallery lock.",style=MaterialTheme.typography.bodySmall)
                Button(onClick={if(current.lock!=LockKind.NONE)dialog="backup" else remoteOperation("backup")},modifier=Modifier.fillMaxWidth()){Text("Back up now")}
                OutlinedButton(onClick={dialog="offload"},enabled=summary.local>0,modifier=Modifier.fillMaxWidth()){Text("Move to Immich / free space")}
                OutlinedButton(onClick={remoteOperation("restore")},enabled=summary.remoteOnly>0,modifier=Modifier.fillMaxWidth()){Text("Make available offline")}
            }
        },confirmButton={TextButton({dialog=null}){Text("Done")}})
    }
    if((dialog=="offload"||dialog=="backup")&&current!=null&&allowed(current)){
        val offload=dialog=="offload"
        AlertDialog(onDismissRequest={dialog=null},title={Text(if(offload)"Free up device space?" else "Back up locked gallery?")},
            text={Text(if(offload)"Each original will be uploaded and downloaded for SHA-256 verification before its local copy is removed. Failed files stay on the device. You can still view the gallery online and restore originals later. Keep a separate Immich server backup." else "Immich originals are not protected by LYD Cam's gallery lock. Continue only if the server account is trusted.")},
            confirmButton={TextButton({remoteOperation(if(offload)"offload" else "backup")}){Text("Continue")}},dismissButton={TextButton({dialog="storage"}){Text("Cancel")}})
    }
    if(remoteResult!=null)AlertDialog(onDismissRequest={remoteResult=null},title={Text("Storage result")},text={Text(remoteResult!!,Modifier.verticalScroll(rememberScrollState()))},confirmButton={TextButton({remoteResult=null}){Text("Done")}})
    if(working&&!importView) AlertDialog(onDismissRequest={},confirmButton={},title={Text("Working…")},text={
        val progress=remoteProgress
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
            if(progress!=null&&progress.second>0){LinearProgressIndicator(progress={progress.first.toFloat()/progress.second},modifier=Modifier.fillMaxWidth());Text("${progress.first} / ${progress.second} files")}
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            if(progress!=null)Text(if(current!=null&&allowed(current))progress.third else "Storage operation in progress")
        }
    })
}

@Composable private fun FileFilters(filter:FileKind?,change:(FileKind?)->Unit) {
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        FilterChip(filter==null,{change(null)},{Text("All")})
        FileKind.entries.forEach{k->FilterChip(filter==k,{change(k)},{Text(when(k){FileKind.RAW->"RAW";FileKind.PHOTO->"Images";FileKind.VIDEO->"Videos"})})}
    }
}
