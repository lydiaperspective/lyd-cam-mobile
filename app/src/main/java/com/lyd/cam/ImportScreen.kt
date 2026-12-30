package com.lyd.cam

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read small previews, never decode a full DSLR original just for a grid cell. */
private fun sourceThumbnail(activity:MainActivity, file:ImportCandidate, limit:Int):Bitmap? {
    val resolver=activity.contentResolver
    runCatching { resolver.loadThumbnail(file.uri,android.util.Size(limit,limit),null) }.getOrNull()?.let{return it}
    if(file.kind==FileKind.VIDEO) return runCatching{
        val retriever=MediaMetadataRetriever()
        try {
            retriever.setDataSource(activity,file.uri)
            retriever.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,limit,limit)
        }finally{retriever.release()}
    }.getOrNull()
    return runCatching {
        val exif=resolver.openInputStream(file.uri)?.use{stream->runCatching{ExifInterface(stream)}.getOrNull()}
        val embedded=if(file.kind==FileKind.RAW) exif?.thumbnail else null
        val bounds=BitmapFactory.Options().apply{inJustDecodeBounds=true}
        if(embedded!=null) BitmapFactory.decodeByteArray(embedded,0,embedded.size,bounds)
        else resolver.openInputStream(file.uri)?.use{BitmapFactory.decodeStream(it,null,bounds)}
        var size=1
        while(maxOf(bounds.outWidth,bounds.outHeight)/size>limit*2)size*=2
        val options=BitmapFactory.Options().apply{inSampleSize=size}
        val b=if(embedded!=null)BitmapFactory.decodeByteArray(embedded,0,embedded.size,options)
            else resolver.openInputStream(file.uri)?.use{BitmapFactory.decodeStream(it,null,options)}
        b?.let{bitmap->
            val matrix=Matrix().apply{
                when(exif?.getAttributeInt(ExifInterface.TAG_ORIENTATION,1)){
                    2->setScale(-1f,1f);3->setRotate(180f);4->setScale(1f,-1f)
                    5->{setRotate(90f);postScale(-1f,1f)};6->setRotate(90f)
                    7->{setRotate(270f);postScale(-1f,1f)};8->setRotate(270f)
                }
            }
            if(matrix.isIdentity)bitmap else Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,matrix,true).also{if(it!==bitmap)bitmap.recycle()}
        }
    }.getOrNull()
}

@Composable private fun SourcePreview(activity:MainActivity,source:ImportCandidate,cache:LruCache<String,Bitmap>,modifier:Modifier,large:Boolean=false) {
    val limit=if(large)1200 else 200
    val key="${source.uri}:${source.modified}:${source.bytes}:$limit"
    // Reset the displayed thumbnail when its source, metadata or preview size changes.
    // The keyed effect is cancelled when the preview is replaced or leaves composition.
    var bitmap by remember(key,cache){mutableStateOf<Bitmap?>(cache.get(key))}
    LaunchedEffect(key,cache){
        if(bitmap==null){
            bitmap=withContext(Dispatchers.IO){
                sourceThumbnail(activity,source,limit)?.also{cache.put(key,it)}
            }
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant),contentAlignment=Alignment.Center){
        val image=bitmap
        if(image!=null)Image(image.asImageBitmap(),source.name,Modifier.fillMaxSize(),contentScale=if(large)ContentScale.Fit else ContentScale.Crop)
        else Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(4.dp)){
            Icon(if(source.kind==FileKind.VIDEO)Icons.Default.Videocam else Icons.Default.Image,null,Modifier.size(32.dp))
            Text(source.name.substringAfterLast('.').uppercase(),style=MaterialTheme.typography.labelSmall)
            if(large)Text("Preview unavailable; original can still be imported.",style=MaterialTheme.typography.bodySmall)
        }
        if(source.kind==FileKind.VIDEO && image!=null)Icon(Icons.Default.Videocam,"Video",tint=Color.White,modifier=Modifier.align(Alignment.BottomEnd).padding(6.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class,ExperimentalFoundationApi::class)
@Composable fun ImportScreen(activity:MainActivity,store:GalleryStore,albums:List<Album>,allowedAlbums:Set<String>,
                             onUnlock:(Album)->Unit,onBusy:(Boolean)->Unit,onDone:()->Unit,back:()->Unit) {
    val scope=rememberCoroutineScope()
    val cache=remember{object:LruCache<String,Bitmap>(20*1024*1024){override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount}}
    var sources by remember{mutableStateOf(emptyList<ImportCandidate>())}
    var selected by remember{mutableStateOf(setOf<String>())}
    var selectedOnly by remember{mutableStateOf(false)}
    var preview by remember{mutableStateOf<ImportCandidate?>(null)}
    var busy by remember{mutableStateOf(false)}
    var progress by remember{mutableStateOf(0 to 0)}
    var status by remember{mutableStateOf("Connect your card reader and choose the SD card or DCIM folder.")}
    var result by remember{mutableStateOf<ImportResult?>(null)}
    var plan by remember{mutableStateOf<ImportPlan?>(null)}
    var confirmDelete by remember{mutableStateOf(false)}
    var deleted by remember{mutableStateOf(false)}
    fun work(value:Boolean){busy=value;onBusy(value);if(!value)progress=0 to 0}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->
        if(uri!=null){
            runCatching{activity.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)}
            work(true);progress=0 to 0;status="Scanning card…";sources=emptyList();selected=emptySet();result=null;plan=null;deleted=false;selectedOnly=false
            cache.evictAll()
            scope.launch {
                val outcome=withContext(Dispatchers.IO){runCatching{store.scan(uri)}}
                outcome.onSuccess{files->
                    sources=files;selected=files.map{it.uri.toString()}.toSet()
                    status="Found ${files.size} compatible files"
                }.onFailure{status="Could not scan: ${it.message}"}
                work(false)
            }
        }
    }
    val today=java.time.LocalDate.now().toString()
    val target=albums.firstOrNull{it.directory=="Import/$today"}
    val targetLocked=target!=null&&target.id !in allowedAlbums
    fun executeImport(p:ImportPlan,policy:DuplicatePolicy){
        plan=null
        val authorized=allowedAlbums.toSet()
        work(true);progress=0 to p.entries.size;status="Copying and verifying originals…"
        scope.launch {
            val r=withContext(Dispatchers.IO){runCatching{
                store.import(p,policy,{it.lock==LockKind.NONE||it.id in authorized}){i,n->activity.runOnUiThread{progress=i to n}}
            }}
            r.onSuccess{result=it;status="Import finished"}
                .onFailure{status="Import failed: ${it.message}"}
            work(false)
        }
    }
    fun checkDuplicates(){
        val files=sources.filter{it.uri.toString() in selected}
        if(files.isEmpty())return
        work(true);progress=0 to files.size;status="Checking selected files against previously imported originals…"
        scope.launch {
            val checked=withContext(Dispatchers.IO){runCatching{
                store.planImport(files){i,n->activity.runOnUiThread{progress=i to n}}
            }}
            work(false)
            checked.onSuccess { p ->
                if(p.duplicateCount>0){plan=p;status="Review duplicates before importing"}
                else executeImport(p,DuplicatePolicy.SKIP)
            }.onFailure{status="Duplicate check failed: ${it.message}"}
        }
    }
    Scaffold(topBar={TopAppBar(title={Text("SD card import")},navigationIcon={IconButton(back,enabled=!busy){Icon(Icons.AutoMirrored.Filled.ArrowBack,"Back")}})}){padding->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal=14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Column(Modifier.weight(1f)){
                    Text(today,style=MaterialTheme.typography.headlineSmall)
                    Text("RAW import gallery",style=MaterialTheme.typography.bodySmall)
                }
                if(result==null)OutlinedButton(onClick={picker.launch(null)},enabled=!busy&&plan==null){
                    Icon(Icons.Default.SdCard,null,Modifier.size(18.dp));Spacer(Modifier.width(5.dp));Text("Choose SD")
                }
            }
            Text(status,style=MaterialTheme.typography.bodySmall)
            if(result==null){
                if(sources.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Text("${selected.size} / ${sources.size} selected",Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
                        TextButton(onClick={selected=sources.map{it.uri.toString()}.toSet()},enabled=!busy&&plan==null){Text("Select all")}
                        TextButton(onClick={selected=emptySet();selectedOnly=false},enabled=!busy&&plan==null){Text("Select none")}
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        FileKind.entries.forEach{kind->
                            val group=sources.filter{it.kind==kind}.map{it.uri.toString()}.toSet()
                            val count=group.count{it in selected}
                            val all=group.isNotEmpty()&&count==group.size
                            FilterChip(selected=all,enabled=group.isNotEmpty()&&!busy&&plan==null,onClick={selected=if(all)selected-group else selected+group},
                                label={Text("${when(kind){FileKind.RAW->"RAW";FileKind.PHOTO->"JPEG/PNG";FileKind.VIDEO->"Video"}} $count/${group.size}")})
                        }
                    }
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Text("Selected only",Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                        Switch(selectedOnly,{selectedOnly=it},enabled=!busy&&plan==null)
                    }
                    val visible=if(selectedOnly)sources.filter{it.uri.toString() in selected}else sources
                    if(visible.isEmpty())Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center){Text("No selected files")}
                    else LazyVerticalGrid(GridCells.Adaptive(108.dp),modifier=Modifier.weight(1f),
                        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=6.dp)){
                        items(visible,key={it.uri.toString()}){file->
                            val id=file.uri.toString();val checked=id in selected
                            Column(Modifier.clip(RoundedCornerShape(10.dp)).background(if(checked)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                                .combinedClickable(enabled=!busy&&plan==null,onClick={selected=if(checked)selected-id else selected+id},onLongClick={preview=file})){
                                Box{
                                    SourcePreview(activity,file,cache,Modifier.fillMaxWidth().aspectRatio(1f).alpha(if(checked)1f else .55f))
                                    Surface(Modifier.align(Alignment.TopEnd).padding(5.dp),shape=RoundedCornerShape(8.dp),color=Color.Black.copy(.68f)){
                                        Icon(if(checked)Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,if(checked)"Selected" else "Not selected",tint=if(checked)MaterialTheme.colorScheme.primary else Color.White,modifier=Modifier.padding(4.dp).size(21.dp))
                                    }
                                }
                                Text(file.name,Modifier.padding(horizontal=5.dp,vertical=3.dp),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelSmall)
                                Text("${file.kind} · ${file.bytes/1024} KiB",Modifier.padding(start=5.dp,bottom=5.dp),style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if(targetLocked)Button(onClick={target?.let(onUnlock)},enabled=!busy&&plan==null){Text("Unlock today's gallery")}
                    Button(enabled=!busy&&selected.isNotEmpty()&&!targetLocked&&plan==null,onClick=::checkDuplicates,modifier=Modifier.fillMaxWidth()){
                        Text("Import ${selected.size} files")
                    }
                }else Spacer(Modifier.weight(1f))
            }else{
                val r=result!!
                Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                    Text("${r.copied.size-r.overwritten} new files",style=MaterialTheme.typography.titleLarge)
                    Text("${r.overwritten} overwritten · ${r.skipped} skipped · ${r.failures.size} failed")
                    Text("New files are grouped by import date. Overwritten originals stay in their existing galleries.")
                    if(r.failures.isNotEmpty())Text("Failed and skipped files will not be deleted from the SD card.",color=MaterialTheme.colorScheme.error)
                }}
                LazyColumn(Modifier.weight(1f)){items(r.failures){Text(it,Modifier.padding(4.dp))}}
                if(!deleted&&r.copied.isNotEmpty())OutlinedButton(onClick={confirmDelete=true},enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Delete verified originals from SD card")}
                Button(onClick=onDone,enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Done")}
            }
            if(busy){
                if(progress.second>0){LinearProgressIndicator(progress={progress.first.toFloat()/progress.second},modifier=Modifier.fillMaxWidth());Text("${progress.first} / ${progress.second}",style=MaterialTheme.typography.labelSmall)}
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    preview?.let{file->AlertDialog(onDismissRequest={preview=null},title={Text(file.name)},text={Column{
        SourcePreview(activity,file,cache,Modifier.fillMaxWidth().heightIn(min=160.dp,max=360.dp).aspectRatio(1f),true)
        Text("${file.kind} · ${file.bytes/1024} KiB")
    }},confirmButton={TextButton({preview=null}){Text("Close")}})}
    plan?.let{p->
        AlertDialog(onDismissRequest={plan=null;status="Review selection"},title={Text("${p.duplicateCount} duplicate files")},
            text={Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)){
                Text("${p.newCount} new files. Duplicates are identified from their exact file contents, not filenames.")
                Text("Skip keeps the existing copies. Overwrite safely replaces identical originals in their existing galleries. Repeated selections and protected duplicates without authorization are skipped.")
                if(p.failures.isNotEmpty())Text("${p.failures.size} files could not be checked and will not be imported.")
                val locked=albums.filter{a->a.id in p.entries.flatMap{it.duplicateAlbumIds}.toSet() && a.id !in allowedAlbums}
                locked.forEach{a->TextButton(onClick={onUnlock(a)}){Text("Unlock ${a.title} for overwrite")}}
                LazyColumn(Modifier.heightIn(max=160.dp)){items(p.entries.filter{it.duplicateIds.isNotEmpty()||it.repeatedSelection}){entry->
                    Text(entry.source.name,Modifier.padding(vertical=3.dp),style=MaterialTheme.typography.bodySmall)
                }}
            }},
            confirmButton={TextButton({executeImport(p,DuplicatePolicy.SKIP)}){Text("Skip duplicates")}},
            dismissButton={Row{
                TextButton({plan=null;status="Review selection"}){Text("Cancel")}
                TextButton({executeImport(p,DuplicatePolicy.OVERWRITE)}){Text("Overwrite")}
            }})
    }
    if(confirmDelete)AlertDialog(onDismissRequest={confirmDelete=false},title={Text("Delete imported files from SD card?")},
        text={Text("Only the ${result?.copied?.size ?: 0} copied and verified files are eligible for deletion. Skipped duplicates stay on the card. Files are checked again against stored originals. This cannot be undone.")},
        confirmButton={TextButton(onClick={
            val r=result ?: return@TextButton;confirmDelete=false;work(true);status="Rechecking and removing verified SD files…"
            scope.launch{
                val outcome=withContext(Dispatchers.IO){runCatching{store.deleteImportedSources(r)}}
                status=outcome.fold({(count,errors)->"Deleted $count SD originals. ${errors.size} could not be removed. "+errors.take(2).joinToString("; ")},{"Deletion failed: ${it.message}"})
                deleted=true;work(false)
            }
        }){Text("Delete from SD card",color=MaterialTheme.colorScheme.error)}},dismissButton={TextButton({confirmDelete=false}){Text("Keep SD files")}})
}
