package com.lyd.cam

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ImportScreen(activity:MainActivity,store:GalleryStore,albums:List<Album>,allowedAlbums:Set<String>,
                             onUnlock:(Album)->Unit,onBusy:(Boolean)->Unit,onDone:()->Unit,back:()->Unit) {
    val scope=rememberCoroutineScope()
    var sources by remember{mutableStateOf(emptyList<ImportCandidate>())}
    var selected by remember{mutableStateOf(setOf<String>())}
    var busy by remember{mutableStateOf(false)}
    var progress by remember{mutableStateOf(0 to 0)}
    var status by remember{mutableStateOf("Connect the card reader and choose the SD card or its DCIM folder.")}
    var result by remember{mutableStateOf<ImportResult?>(null)}
    var confirmDelete by remember{mutableStateOf(false)}
    var deleted by remember{mutableStateOf(false)}
    fun work(value:Boolean){busy=value;onBusy(value)}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->
        if(uri!=null){
            runCatching{activity.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)}
            work(true);status="Scanning card…";sources=emptyList();selected=emptySet();result=null;deleted=false
            scope.launch {
                val outcome=withContext(Dispatchers.IO){runCatching{store.scan(uri)}}
                outcome.onSuccess{files->sources=files;selected=files.map{it.uri.toString()}.toSet();status="Found ${files.size} compatible files"}
                    .onFailure{status="Could not scan: ${it.message}"}
                work(false)
            }
        }
    }
    val today=java.time.LocalDate.now().toString()
    val target=albums.firstOrNull{it.directory=="Import/$today"}
    val targetLocked=target!=null&&target.id !in allowedAlbums
    Scaffold(topBar={TopAppBar(title={Text("SD card import")},navigationIcon={IconButton(back,enabled=!busy){Icon(Icons.Default.ArrowBack,"Back")}})}){padding->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Import to $today",style=MaterialTheme.typography.headlineSmall)
            Text("RAW gallery · Originals copied without conversion")
            Text("Import / $today / file year / month / day",style=MaterialTheme.typography.bodySmall)
            Text(status)
            if(result==null){
                OutlinedButton(onClick={picker.launch(null)},enabled=!busy){Icon(Icons.Default.SdCard,null);Spacer(Modifier.width(8.dp));Text("Choose SD card")}
                if(sources.isNotEmpty()) {
                    FileKind.entries.forEach { kind->
                        val group=sources.filter{it.kind==kind}.map{it.uri.toString()}.toSet()
                        val enabled=group.isNotEmpty()
                        val all=enabled&&group.all{it in selected}
                        Row(Modifier.fillMaxWidth().clickable(enabled=enabled&&!busy){selected=if(all)selected-group else selected+group},verticalAlignment=Alignment.CenterVertically) {
                            Checkbox(all,{selected=if(it)selected+group else selected-group},enabled=enabled&&!busy)
                            Text(when(kind){FileKind.RAW->"RAW (including Canon CR2)";FileKind.PHOTO->"JPEG / PNG and other images";FileKind.VIDEO->"Video files"},Modifier.weight(1f))
                            Text("${group.count{it in selected}} / ${group.size}")
                        }
                    }
                    HorizontalDivider()
                    LazyColumn(Modifier.weight(1f)){
                        items(sources,key={it.uri.toString()}) { file->
                            val id=file.uri.toString();val checked=id in selected
                            ListItem(headlineContent={Text(file.name,maxLines=1,overflow=TextOverflow.Ellipsis)},supportingContent={Text("${file.kind} · ${file.bytes/1024} KiB")},
                                leadingContent={Checkbox(checked,null)},modifier=Modifier.clickable(enabled=!busy){selected=if(checked)selected-id else selected+id})
                        }
                    }
                    if(targetLocked) Button(onClick={target?.let(onUnlock)}){Text("Unlock today's gallery")}
                    Button(enabled=!busy&&selected.isNotEmpty()&&!targetLocked,onClick={
                        val files=sources.filter{it.uri.toString() in selected};val authorized=allowedAlbums.toSet()
                        work(true);progress=0 to files.size;status="Copying and verifying originals…"
                        scope.launch {
                            val r=withContext(Dispatchers.IO){runCatching{store.import(files,{it.lock==LockKind.NONE||it.id in authorized}){i,n->activity.runOnUiThread{progress=i to n}}}}
                            r.onSuccess{result=it;status="${it.copied.size} files imported, ${it.failures.size} failed"}
                                .onFailure{status="Import failed: ${it.message}"}
                            work(false)
                        }
                    },modifier=Modifier.fillMaxWidth()){Text("Import ${selected.size} files")}
                }
            } else {
                val r=result!!
                Card(Modifier.fillMaxWidth()){Column(Modifier.padding(16.dp)){
                    Text("${r.copied.size} copied and verified",style=MaterialTheme.typography.titleLarge)
                    Text("All imported dates appear together in the $today gallery.")
                    if(r.failures.isNotEmpty())Text("${r.failures.size} failed. Failed files will not be deleted.",color=MaterialTheme.colorScheme.error)
                }}
                LazyColumn(Modifier.weight(1f)){items(r.failures){Text(it,Modifier.padding(4.dp))}}
                if(!deleted&&r.copied.isNotEmpty())OutlinedButton(onClick={confirmDelete=true},enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Delete verified originals from SD card")}
                Button(onClick=onDone,enabled=!busy,modifier=Modifier.fillMaxWidth()){Text("Done")}
            }
            if(busy){
                if(progress.second>0){LinearProgressIndicator(progress={progress.first.toFloat()/progress.second},modifier=Modifier.fillMaxWidth());Text("${progress.first} / ${progress.second}")}
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
    if(confirmDelete)AlertDialog(onDismissRequest={confirmDelete=false},title={Text("Delete imported files from SD card?")},
        text={Text("Only the ${result?.copied?.size ?: 0} verified files will be eligible for deletion. Files will be checked again against their stored copies before removal. This cannot be undone.")},
        confirmButton={TextButton(onClick={
            val r=result ?: return@TextButton;confirmDelete=false;work(true);status="Rechecking and removing verified SD files…"
            scope.launch{
                val outcome=withContext(Dispatchers.IO){runCatching{store.deleteImportedSources(r)}}
                status=outcome.fold({(count,errors)->"Deleted $count SD originals. ${errors.size} could not be removed. "+errors.take(2).joinToString("; ")},{ "Deletion failed: ${it.message}" })
                deleted=true;work(false)
            }
        }){Text("Delete from SD card",color=MaterialTheme.colorScheme.error)}},dismissButton={TextButton({confirmDelete=false}){Text("Keep SD files")}})
}
